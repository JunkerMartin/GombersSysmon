package de.gombers.sysmon.server;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.sun.net.httpserver.HttpServer;

import de.gombers.sysmon.common.Config;
import de.gombers.sysmon.common.UniversalMarshaller;
import de.gombers.sysmon.common.bindings.dto.AliveListType;
import de.gombers.sysmon.common.bindings.dto.ErrorType;
import de.gombers.sysmon.common.notify.Notifier;
import de.gombers.sysmon.server.sources.Memory;
import de.gombers.sysmon.server.sources.StillAliveFile;
import de.gombers.sysmon.server.sources.Storage;
import de.gombers.sysmon.server.sources.Temperature;

/**
 * SysmonAgent – läuft auf dem Ubuntu-Rechner, prüft regelmäßig alle Quellen (RAM, Swap,
 * Speicherplatz, Temperaturen, Lebenszeichen anderer Programme) und meldet Fehler selbst
 * per Pushover und E-Mail.
 *
 * <p>Unter GET /alive liefert er sein eigenes Lebenszeichen (AliveListType als XML).
 * Der SysmonWatcher auf dem Raspberry Pi fragt nur noch das ab.
 *
 * <p>Aufruf: java -jar sysmon-agent.jar /etc/sysmon/agent.properties [--once | --test]
 * <ul>
 * <li>--once: alle Werte und Fehler anzeigen, nichts senden</li>
 * <li>--test: Testnachricht über Pushover und Mail senden</li>
 * </ul>
 */
public class SysmonAgent {

    private static final Logger LOGGER = LoggerFactory.getLogger(SysmonAgent.class);

    private final Config cfg;
    private final Monitor monitor;
    private final Notifier notifier;

    SysmonAgent(Config cfg) {
        this.cfg = cfg;
        this.notifier = new Notifier(cfg);
        this.monitor = new Monitor(cfg, sources(cfg), notifier::send, cfg.str("host.name", Helper.hostname()));
    }

    /** Alle überwachten Quellen. Neue Quelle = hier eine Zeile ergänzen. */
    static List<SourceAnalyzer> sources(Config cfg) {
        List<SourceAnalyzer> list = new ArrayList<>(List.of(
                new Memory(cfg),
                new Storage(cfg),
                new Temperature(cfg)));
        for (String name : cfg.list("stillalive.sources")) {
            list.add(new StillAliveFile(name, cfg));
        }
        return list;
    }

    public static void main(String[] args) throws Exception {
        Config cfg = args.length > 0 && !args[0].startsWith("--") ? Config.load(Path.of(args[0])) : Config.empty();
        Set<String> flags = Set.copyOf(List.of(args));
        SysmonAgent agent = new SysmonAgent(cfg);

        if (flags.contains("--test")) {
            Notifier.Result r = agent.notifier.send("SysMon Testnachricht",
                    "Der Server auf " + Helper.hostname() + " ist korrekt eingerichtet.", Notifier.Priority.NORMAL);
            System.out.println(r.ok() ? "Testnachricht verschickt." : "Fehler: " + r);
            System.exit(r.ok() ? 0 : 1);
        }
        if (flags.contains("--once")) {
            agent.printOnce();
            return;
        }
        agent.start();
    }

    // ------------------------------------------------------------------ Betrieb

    void start() throws IOException {
        long interval = cfg.lng("check.interval.seconds", 60);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "sysmon-check");
            t.setDaemon(false);
            return t;
        });
        // fester Abstand zwischen zwei Läufen; runOnce wirft nie, sonst würde die Wiederholung enden
        scheduler.scheduleWithFixedDelay(monitor::runOnce, 0, interval, TimeUnit.SECONDS);
        serveAlive();
        LOGGER.info("SysmonAgent gestartet, {} Quellen, Intervall {} s", monitor.sources().size(), interval);
    }

    /** GET /alive – Lebenszeichen für den Watcher. Zugriff nur mit Token und von erlaubten Adressen. */
    void serveAlive() throws IOException {
        String bind = cfg.str("listen.address", "0.0.0.0");
        int port = cfg.integer("listen.port", 9123);
        byte[] token = cfg.str("token", "").getBytes(StandardCharsets.UTF_8);
        Set<String> allowed = Set.copyOf(cfg.list("allowed.clients"));
        if (token.length == 0) {
            throw new IllegalStateException("token muss in der Konfiguration gesetzt sein");
        }

        HttpServer server = HttpServer.create(new InetSocketAddress(bind, port), 0);
        server.createContext("/alive", ex -> {
            try (ex) {
                String client = ex.getRemoteAddress().getAddress().getHostAddress();
                if (!allowed.isEmpty() && !allowed.contains(client)) {
                    ex.sendResponseHeaders(403, -1);
                    return;
                }
                byte[] sent = Optional.ofNullable(ex.getRequestHeaders().getFirst("X-Sysmon-Token")).orElse("")
                        .getBytes(StandardCharsets.UTF_8);
                if (!MessageDigest.isEqual(token, sent)) {
                    ex.sendResponseHeaders(401, -1);
                    return;
                }
                if (!"GET".equals(ex.getRequestMethod())) {
                    ex.sendResponseHeaders(405, -1);
                    return;
                }

                AliveListType list = new AliveListType();
                list.getAlives().add(monitor.alive());
                String xml = UniversalMarshaller.getInstance().marshal(list);
                if (xml == null) {
                    ex.sendResponseHeaders(500, -1);
                    return;
                }
                byte[] body = xml.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/xml; charset=utf-8");
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
            } catch (Exception e) {
                LOGGER.error("Fehler bei Anfrage", e);
            }
        });
        server.setExecutor(Executors.newSingleThreadExecutor());
        server.start();
        LOGGER.info("/alive erreichbar auf {}:{}", bind, port);
    }

    // ------------------------------------------------------------------ --once

    /** Zeigt alle Messwerte mit Bewertung und alle Fehler. Sendet nichts. */
    void printOnce() {
        for (SourceAnalyzer s : monitor.sources()) {
            System.out.println("== " + s.name());
            if (s instanceof MetricSource ms) {
                try {
                    for (Metric m : ms.measure()) {
                        Double max = ms.maxFor(m.key());
                        String state = max == null ? "--  " : m.value() > max ? "FEHL" : "OK  ";
                        String limit = max == null ? "nicht überwacht" : String.format(Locale.GERMANY, "Grenze %.0f", max);
                        System.out.printf(Locale.GERMANY, "[%s] %s: %.1f %s (%s)%n", state, m.label(), m.value(), m.unit(), limit);
                    }
                } catch (IOException e) {
                    System.out.println("[FEHL] Messung fehlgeschlagen: " + e);
                }
            } else {
                try {
                    List<ErrorType> errors = s.check();
                    if (errors.isEmpty()) {
                        System.out.println("[OK  ] in Ordnung");
                    }
                    errors.forEach(e -> System.out.println("[FEHL] " + Errors.describe(e)));
                } catch (Exception e) {
                    System.out.println("[FEHL] Prüfung fehlgeschlagen: " + e);
                }
            }
        }
    }
}
