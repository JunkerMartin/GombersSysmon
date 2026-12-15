package de.gombers.sysmon.watcher;

import javax.net.ssl.*;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

/**
 * SysmonWatcher – läuft auf dem Raspberry Pi, fragt einen oder mehrere SysmonAgents ab,
 * bewertet die Werte gegen Schwellen und warnt per Pushover und E-Mail.
 * Meldet außerdem, wenn ein Rechner nicht mehr erreichbar ist.
 *
 * Java 21+ (läuft auf Java 25), keine externen Bibliotheken (eigener SMTP-Client).
 *
 * Aufruf: java -jar sysmon-watcher.jar /etc/sysmon/watcher.properties [--once | --test]
 */
public class SysmonWatcher {
	
	@SuppressWarnings("unused")
	private final static Logger LOGGER = LoggerFactory.getLogger(SysmonWatcher.class);

    enum Level { OK, WARN, CRIT }

    record Metric(String key, double value, String unit, String label) {}

    record Thresholds(double warn, double crit) {
        Level level(double v) {
            return v >= crit ? Level.CRIT : v >= warn ? Level.WARN : Level.OK;
        }
    }

    record State(Level level, Instant lastSent) {}

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss");

    private final Properties cfg;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Map<String, State> states = new HashMap<>();
    private final Map<String, Integer> failures = new HashMap<>();
    private final Map<String, Instant> downSince = new HashMap<>();

    SysmonWatcher(Properties cfg) { this.cfg = cfg; }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("Aufruf: java -jar sysmon-watcher.jar watcher.properties [--once|--test]");
            System.exit(2);
        }
        var p = new Properties();
        try (var r = Files.newBufferedReader(Path.of(args[0]), StandardCharsets.UTF_8)) { p.load(r); }
        var w = new SysmonWatcher(p);
        var flags = Set.copyOf(Arrays.asList(args));

        if (flags.contains("--test")) {
            w.notifyAll("SysMon Testnachricht", "Der Wächter auf dem Raspberry Pi ist korrekt eingerichtet.", Level.WARN);
        } else if (flags.contains("--once")) {
            for (String t : w.targets()) {
                System.out.println("== " + t);
                for (Metric m : w.fetch(t)) {
                    Thresholds th = w.thresholds(m.key());
                    System.out.println(th == null
                            ? String.format(Locale.GERMANY, "[--]   %s: %.1f %s (nicht überwacht)", m.label(), m.value(), m.unit())
                            : String.format(Locale.GERMANY, "[%-4s] %s: %.1f %s (Warnung %.0f / kritisch %.0f)",
                                    th.level(m.value()), m.label(), m.value(), m.unit(), th.warn(), th.crit()));
                }
            }
        } else {
            w.loop();
        }
    }

    // ------------------------------------------------------------------ Hauptschleife

    void loop() throws InterruptedException {
        long interval = Long.parseLong(cfg.getProperty("check.interval.seconds", "60").trim());
        LOGGER.info("Wächter gestartet, Ziele: " + targets() + ", Intervall " + interval + " s");
        while (true) {
            for (String t : targets()) {
                try {
                    List<Metric> metrics = fetch(t);
                    reachable(t);
                    evaluate(t, metrics);
                } catch (Exception e) {
                    unreachable(t, e);
                }
            }
            Thread.sleep(Duration.ofSeconds(interval));
        }
    }

    List<String> targets() {
        return Arrays.stream(cfg.getProperty("targets", "").split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    // ------------------------------------------------------------------ Erreichbarkeit

    void unreachable(String t, Exception e) {
        int n = failures.merge(t, 1, Integer::sum);
        downSince.putIfAbsent(t, Instant.now());
        if (n < Integer.parseInt(cfg.getProperty("unreachable.after.checks", "3").trim())) return;

        String key = t + "|reachability";
        State prev = states.get(key);
        Instant now = Instant.now();
        if (prev == null || Duration.between(prev.lastSent(), now).compareTo(repeat()) >= 0) {
            String since = LocalDateTime.ofInstant(downSince.get(t), ZoneId.systemDefault()).format(TS);
            notifyAll("KRITISCH: " + t + " nicht erreichbar",
                    "%s antwortet seit %s nicht (%d Fehlversuche).\nLetzter Fehler: %s".formatted(t, since, n, e), Level.CRIT);
            states.put(key, new State(Level.CRIT, now));
        }
    }

    void reachable(String t) {
        failures.remove(t);
        Instant since = downSince.remove(t);
        if (states.remove(t + "|reachability") != null && bool("alert.send.recovery", true)) {
            long minutes = since == null ? 0 : Duration.between(since, Instant.now()).toMinutes();
            notifyAll("Wieder erreichbar: " + t, t + " antwortet wieder (Ausfall ca. " + minutes + " Minuten).", Level.OK);
        }
    }

    // ------------------------------------------------------------------ Bewertung

    void evaluate(String t, List<Metric> metrics) {
        double hyst = Double.parseDouble(cfg.getProperty("alert.hysteresis", "3").trim());
        Instant now = Instant.now();
        List<String> problems = new ArrayList<>();
        List<String> recovered = new ArrayList<>();
        Level worst = Level.OK;

        for (Metric m : metrics) {
            Thresholds th = thresholds(m.key());
            if (th == null) continue;
            String key = t + "|" + m.key();
            State prev = states.getOrDefault(key, new State(Level.OK, Instant.EPOCH));
            Level lvl = th.level(m.value());

            // Hysterese: erst "erholt", wenn deutlich unter der Schwelle
            if (lvl.compareTo(prev.level()) < 0) {
                double limit = prev.level() == Level.CRIT ? th.crit() : th.warn();
                if (m.value() > limit - hyst) lvl = prev.level();
            }
            String text = String.format(Locale.GERMANY, "%s: %.1f %s (Warnung ab %.0f, kritisch ab %.0f)",
                    m.label(), m.value(), m.unit(), th.warn(), th.crit());

            if (lvl == Level.OK) {
                if (prev.level() != Level.OK) recovered.add(text);
                states.remove(key);
            } else if (lvl.compareTo(prev.level()) > 0 || Duration.between(prev.lastSent(), now).compareTo(repeat()) >= 0) {
                problems.add((lvl == Level.CRIT ? "KRITISCH – " : "Warnung – ") + text);
                if (lvl.compareTo(worst) > 0) worst = lvl;
                states.put(key, new State(lvl, now));
            } else {
                states.put(key, new State(lvl, prev.lastSent()));
            }
        }

        if (!problems.isEmpty())
            notifyAll((worst == Level.CRIT ? "KRITISCH: " : "Warnung: ") + t, String.join("\n", problems), worst);
        if (!recovered.isEmpty() && bool("alert.send.recovery", true))
            notifyAll("Wieder OK: " + t, String.join("\n", recovered), Level.OK);
    }

    /** Schwellen für einen Messwert, vom speziellsten zum allgemeinsten Schlüssel; null = nicht überwacht. */
    Thresholds thresholds(String key) {
        List<String> candidates = new ArrayList<>(List.of(key));          // z. B. disk./mnt/backup, temp.nvme/Composite
        if (key.startsWith("temp.")) {
            for (String ign : cfg.getProperty("temp.ignore", "").split(",")) {
                String i = "temp." + ign.trim();
                if (!ign.isBlank() && (key.equals(i) || key.startsWith(i + "/"))) return null;
            }
            if (key.contains("/")) candidates.add(key.substring(0, key.indexOf('/'))); // ganzer Chip, z. B. temp.nvme
            candidates.add("temp");
        }
        if (key.startsWith("disk.")) candidates.add("disk");

        Double warn = null, crit = null;
        for (String c : candidates) {
            if (warn == null) warn = num(c + ".warn");
            if (crit == null) crit = num(c + ".crit");
        }
        return warn == null || crit == null ? null : new Thresholds(warn, crit);
    }

    // ------------------------------------------------------------------ Abruf

    List<Metric> fetch(String t) throws IOException, InterruptedException {
        String url = cfg.getProperty("target." + t + ".url");
        if (url == null) throw new IOException("target." + t + ".url fehlt");
        var req = HttpRequest.newBuilder(URI.create(url.trim()))
                .timeout(Duration.ofSeconds(10))
                .header("X-Sysmon-Token", cfg.getProperty("target." + t + ".token", "").trim())
                .GET().build();
        var res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (res.statusCode() != 200) throw new IOException("HTTP " + res.statusCode());

        return res.body().lines()
                .map(l -> l.split("\t", 4))
                .filter(f -> f.length == 4 && !f[0].equals("host"))
                .map(f -> new Metric(f[0], Double.parseDouble(f[1]), f[2], f[3]))
                .toList();
    }

    // ------------------------------------------------------------------ Benachrichtigung

    void notifyAll(String title, String message, Level level) {
        String body = message + "\n\nZeit: " + LocalDateTime.now().format(TS);
        LOGGER.info(title + " | " + message.replace("\n", " | "));
        if (bool("pushover.enabled", true)) {
            try { pushover(title, body, level); } catch (Exception e) { LOGGER.error("Pushover fehlgeschlagen: " + e); }
        }
        if (bool("mail.enabled", true)) {
            try { mail("[SysMon] " + title, body); } catch (Exception e) { LOGGER.error("Mail fehlgeschlagen: " + e); }
        }
    }

    void pushover(String title, String message, Level level) throws IOException, InterruptedException {
        String prio = (switch (level) {
            case CRIT -> cfg.getProperty("pushover.priority.crit", "1");
            case WARN -> cfg.getProperty("pushover.priority.warn", "0");
            case OK   -> cfg.getProperty("pushover.priority.ok", "-1");
        }).trim();

        var form = new LinkedHashMap<String, String>();
        form.put("token", cfg.getProperty("pushover.token", "").trim());
        form.put("user", cfg.getProperty("pushover.user", "").trim());
        form.put("title", title);
        form.put("message", message);
        form.put("priority", prio);
        if (prio.equals("2")) { form.put("retry", "300"); form.put("expire", "3600"); } // Notfall-Priorität
        String device = cfg.getProperty("pushover.device", "").trim();
        if (!device.isEmpty()) form.put("device", device);

        String encoded = form.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        var req = HttpRequest.newBuilder(URI.create("https://api.pushover.net/1/messages.json"))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(encoded))
                .build();
        var res = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200) throw new IOException("HTTP " + res.statusCode() + ": " + res.body());
    }

    /** Minimaler SMTP-Client: STARTTLS (587), SSL (465) oder unverschlüsselt (none), AUTH LOGIN. */
    void mail(String subject, String body) throws IOException {
        String host = cfg.getProperty("mail.smtp.host", "").trim();
        int port = Integer.parseInt(cfg.getProperty("mail.smtp.port", "587").trim());
        String security = cfg.getProperty("mail.smtp.security", "starttls").trim().toLowerCase(Locale.ROOT);
        String user = cfg.getProperty("mail.smtp.user", "").trim();
        String pass = cfg.getProperty("mail.smtp.password", "");
        String from = cfg.getProperty("mail.from", user).trim();
        List<String> to = Arrays.stream(cfg.getProperty("mail.to", "").split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
        if (host.isEmpty() || to.isEmpty()) throw new IOException("mail.smtp.host / mail.to fehlen");
        LOGGER.info("user=[} - pass=[}", user, pass);

        Socket s;
        if (security.equals("ssl")) {
            s = tls(null, host, port);
        } else {
            s = new Socket();
            s.connect(new InetSocketAddress(host, port), 10_000);
        }
        s.setSoTimeout(20_000);
        try {
            var smtp = new Smtp(s);
            smtp.expect(220);
            smtp.cmd("EHLO sysmon", 250);
            if (security.equals("starttls")) {
                smtp.cmd("STARTTLS", 220);
                s = tls(s, host, port);
                smtp = new Smtp(s);
                smtp.cmd("EHLO sysmon", 250);
            }
            if (!user.isEmpty()) {
                smtp.cmd("AUTH LOGIN", 334);
                smtp.cmd(b64(user), 334);
                smtp.cmd(b64(pass), 235);
            }
            smtp.cmd("MAIL FROM:<" + from + ">", 250);
            for (String rcpt : to) smtp.cmd("RCPT TO:<" + rcpt + ">", 250, 251);
            smtp.cmd("DATA", 354);

            String date = ZonedDateTime.now().format(DateTimeFormatter.RFC_1123_DATE_TIME);
            String msg = """
                    From: %s\r
                    To: %s\r
                    Subject: =?UTF-8?B?%s?=\r
                    Date: %s\r
                    MIME-Version: 1.0\r
                    Content-Type: text/plain; charset=UTF-8\r
                    Content-Transfer-Encoding: base64\r
                    \r
                    %s\r
                    .""".formatted(from, String.join(", ", to), b64(subject), date,
                    Base64.getMimeEncoder().encodeToString(body.getBytes(StandardCharsets.UTF_8)));
            smtp.cmd(msg, 250);
            smtp.cmd("QUIT", 221);
        } finally {
            s.close();
        }
    }

    /** Baut eine TLS-Verbindung auf (neu oder per STARTTLS-Upgrade) und prüft das Zertifikat gegen den Hostnamen. */
    static Socket tls(Socket plain, String host, int port) throws IOException {
        var f = (SSLSocketFactory) SSLSocketFactory.getDefault();
        SSLSocket ssl;
        if (plain != null) {
            ssl = (SSLSocket) f.createSocket(plain, host, port, true);
        } else {
            ssl = (SSLSocket) f.createSocket();
            ssl.connect(new InetSocketAddress(host, port), 10_000);
        }
        var params = ssl.getSSLParameters();
        params.setEndpointIdentificationAlgorithm("HTTPS");
        ssl.setSSLParameters(params);
        ssl.startHandshake();
        return ssl;
    }

    static final class Smtp {
        private final BufferedReader in;
        private final Writer out;

        Smtp(Socket s) throws IOException {
            in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            out = new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8);
        }

        void cmd(String line, int... ok) throws IOException {
        	LOGGER.info(line);
            out.write(line + "\r\n");
            out.flush();
            expect(ok);
        }

        void expect(int... ok) throws IOException {
            String line;
            do {
                line = in.readLine();
                if (line == null) throw new IOException("SMTP-Verbindung geschlossen");
            } while (line.length() > 3 && line.charAt(3) == '-'); // mehrzeilige Antwort
            int code = Integer.parseInt(line.substring(0, 3));
            for (int c : ok) if (c == code) return;
            throw new IOException("SMTP: " + line);
        }
    }

    // ------------------------------------------------------------------ Hilfsfunktionen

    Duration repeat() { return Duration.ofMinutes(Long.parseLong(cfg.getProperty("alert.repeat.minutes", "60").trim())); }

    boolean bool(String k, boolean def) {
        String v = cfg.getProperty(k);
        return v == null ? def : Boolean.parseBoolean(v.trim());
    }

    Double num(String k) {
        String v = cfg.getProperty(k);
        return v == null || v.isBlank() ? null : Double.valueOf(v.trim());
    }

    static String b64(String s) { return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8)); }
}
