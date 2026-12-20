package de.gombers.sysmon.watcher;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import de.gombers.sysmon.common.Config;
import de.gombers.sysmon.common.UniversalMarshaller;
import de.gombers.sysmon.common.alive.StillAlive;
import de.gombers.sysmon.common.bindings.dto.AliveListType;
import de.gombers.sysmon.common.bindings.dto.AliveStatus;
import de.gombers.sysmon.common.bindings.dto.AliveType;
import de.gombers.sysmon.common.notify.Notifier;
import de.gombers.sysmon.common.notify.Notifier.Priority;

/**
 * SysmonWatcher – läuft auf dem Raspberry Pi und prüft nur noch, ob die Server leben.
 * Die eigentlichen Fehler (Platte voll, Sungrow läuft nicht, …) melden die Server selbst.
 *
 * <p>Je Server wird GET /alive abgefragt. Gemeldet wird, wenn
 * <ul>
 * <li>der Server mehrmals in Folge nicht antwortet (UNREACHABLE),</li>
 * <li>sein letzter Prüflauf zu alt ist – die Prüfschleife hängt oder ist tot (TIME),</li>
 * <li>er Status ERROR meldet – Prüflauf abgebrochen oder Versand fehlgeschlagen (ERROR).</li>
 * </ul>
 *
 * <p>Aufruf: java -jar sysmon-watcher.jar /etc/sysmon/watcher.properties [--once | --test]
 */
public class SysmonWatcher {

    private static final Logger LOGGER = LoggerFactory.getLogger(SysmonWatcher.class);

    /** PENDING = einzelner Fehlversuch, noch kein Urteil – ändert am gemeldeten Zustand nichts. */
    enum Problem { NONE, PENDING, UNREACHABLE, TIME, ERROR }

    /** Ergebnis einer Abfrage. */
    record Check(Problem problem, String text) {
        static Check ok(String text) {
            return new Check(Problem.NONE, text);
        }
    }

    private record State(Problem problem, Instant lastSent) {}

    private final Config cfg;
    private final Notifier notifier;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Map<String, State> states = new HashMap<>();
    private final Map<String, Integer> failures = new HashMap<>();
    private final Map<String, Instant> problemSince = new HashMap<>();

    SysmonWatcher(Config cfg) {
        this.cfg = cfg;
        this.notifier = new Notifier(cfg);
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1 || args[0].startsWith("--")) {
            System.err.println("Aufruf: java -jar sysmon-watcher.jar watcher.properties [--once|--test]");
            System.exit(2);
        }
        var w = new SysmonWatcher(Config.load(Path.of(args[0])));
        Set<String> flags = Set.copyOf(List.of(args));

        if (flags.contains("--test")) {
            Notifier.Result r = w.notifier.send("SysMon Testnachricht",
                    "Der Wächter auf dem Raspberry Pi ist korrekt eingerichtet.", Priority.NORMAL);
            System.out.println(r.ok() ? "Testnachricht verschickt." : "Fehler: " + r);
            System.exit(r.ok() ? 0 : 1);
        } else if (flags.contains("--once")) {
            for (String t : w.targets()) {
                Check c = w.check(t);
                System.out.printf("[%s] %s: %s%n", c.problem() == Problem.NONE ? "OK  " : c.problem(), t, c.text());
            }
        } else {
            w.loop();
        }
    }

    // ------------------------------------------------------------------ Hauptschleife

    void loop() throws InterruptedException {
        long interval = cfg.lng("check.interval.seconds", 60);
        LOGGER.info("Wächter gestartet, Ziele: {}, Intervall {} s", targets(), interval);
        while (true) {
            for (String t : targets()) {
                try {
                    evaluate(t, check(t));
                } catch (Exception e) { // darf die Schleife nie beenden
                    LOGGER.error("Prüfung von {} abgebrochen", t, e);
                }
            }
            Thread.sleep(Duration.ofSeconds(interval));
        }
    }

    List<String> targets() {
        return cfg.list("targets");
    }

    // ------------------------------------------------------------------ Prüfung

    /** Fragt /alive ab und bewertet die Antwort. Wirft nie. */
    Check check(String t) {
        AliveListType list;
        try {
            list = UniversalMarshaller.getInstance().unmarshal(fetch(t), AliveListType.class);
        } catch (Exception e) {
            int n = failures.merge(t, 1, Integer::sum);
            int after = cfg.integer("unreachable.after.checks", 3);
            // z. B. ConnectException hat keine Nachricht – dann wenigstens den Typ nennen
            String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return n >= after
                    ? new Check(Problem.UNREACHABLE, "antwortet nicht (" + n + " Fehlversuche): " + why)
                    : new Check(Problem.PENDING, "Fehlversuch " + n + " von " + after + ": " + why);
        }
        failures.remove(t);

        Optional<AliveType> latest = StillAlive.latest(list);
        if (latest.isEmpty()) {
            return new Check(Problem.ERROR, "Antwort enthält kein Lebenszeichen");
        }
        AliveType a = latest.get();
        long maxAge = cfg.lng("alive.max.age.minutes", 5);
        long minutes = Duration.between(a.getTimestamp(), ZonedDateTime.now()).toMinutes();
        if (minutes > maxAge) {
            return new Check(Problem.TIME, "letzter Prüflauf vor " + minutes + " Minuten – die Prüfschleife hängt oder läuft nicht");
        }
        if (a.getStatus() != AliveStatus.OK) {
            return new Check(Problem.ERROR, a.getMsg() == null ? "Status " + a.getStatus() : a.getMsg());
        }
        return Check.ok(a.getMsg() == null ? "läuft" : "läuft (" + a.getMsg() + ")");
    }

    private String fetch(String t) throws Exception {
        String url = cfg.str("target." + t + ".url", null);
        if (url == null) {
            throw new IllegalStateException("target." + t + ".url fehlt");
        }
        var req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("X-Sysmon-Token", cfg.str("target." + t + ".token", ""))
                .GET().build();
        var res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (res.statusCode() != 200) {
            throw new IllegalStateException("HTTP " + res.statusCode());
        }
        return res.body();
    }

    // ------------------------------------------------------------------ Melden

    /** Meldet neue Probleme sofort, bestehende nach alert.repeat.minutes erneut, Erholung einmal. */
    void evaluate(String t, Check c) {
        if (c.problem() == Problem.PENDING) {
            return;
        }
        State prev = states.get(t);
        Instant now = Instant.now();

        if (c.problem() == Problem.NONE) {
            if (prev != null) {
                states.remove(t);
                Instant since = problemSince.remove(t);
                long minutes = since == null ? 0 : Duration.between(since, now).toMinutes();
                if (cfg.bool("alert.send.recovery", true)) {
                    notifier.send("Wieder OK: " + t, t + " läuft wieder (Störung ca. " + minutes + " Minuten).", Priority.LOW);
                }
            }
            return;
        }

        problemSince.putIfAbsent(t, now);
        boolean changed = prev == null || prev.problem() != c.problem();
        boolean due = prev != null && Duration.between(prev.lastSent(), now).compareTo(cfg.minutes("alert.repeat.minutes", 60)) >= 0;
        if (changed || due) {
            Notifier.Result r = notifier.send(title(t, c.problem()), t + " " + c.text(), Priority.HIGH);
            // komplett gescheitert: beim nächsten Durchlauf erneut versuchen
            states.put(t, new State(c.problem(), r.anyDelivered() ? now : Instant.EPOCH));
        }
    }

    private static String title(String t, Problem p) {
        return switch (p) {
            case UNREACHABLE -> "KRITISCH: " + t + " nicht erreichbar";
            case TIME -> "KRITISCH: Überwachung auf " + t + " steht";
            case ERROR -> "Fehler in der Überwachung auf " + t;
            case NONE, PENDING -> t;
        };
    }
}
