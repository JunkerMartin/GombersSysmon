package de.gombers.sysmon.common.notify;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import de.gombers.sysmon.common.Config;

/**
 * Verschickt eine Nachricht über alle eingeschalteten Kanäle (Pushover, E-Mail).
 *
 * <p>Konfiguration (Auszug):
 * <pre>
 * pushover.enabled=true
 * pushover.token=…   pushover.user=…   pushover.device=
 * pushover.priority.high=1  pushover.priority.normal=0  pushover.priority.low=-1
 * mail.enabled=true
 * mail.smtp.host=…  mail.smtp.port=587  mail.smtp.security=starttls|ssl|none
 * mail.smtp.user=…  mail.smtp.password=…  mail.from=…  mail.to=a@x.de, b@y.de
 * </pre>
 */
public final class Notifier {

    private static final Logger LOGGER = LoggerFactory.getLogger(Notifier.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss");

    /** Dringlichkeit; wird bei Pushover auf die konfigurierte Priorität abgebildet. */
    public enum Priority {
        /** z. B. Rechner nicht erreichbar – durchbricht Ruhezeiten (Pushover 1). */
        HIGH,
        /** normale Warnung (Pushover 0). */
        NORMAL,
        /** Entwarnung, Info (Pushover -1, ohne Ton). */
        LOW
    }

    /** Ergebnis eines Versands: wie viele Kanäle versucht wurden und welche fehlgeschlagen sind. */
    public record Result(int attempted, List<String> failures) {
        public boolean ok() {
            return failures.isEmpty();
        }

        /** Mindestens ein Kanal hat die Nachricht zugestellt. */
        public boolean anyDelivered() {
            return attempted > failures.size();
        }

        @Override
        public String toString() {
            return ok() ? "OK" : String.join("; ", failures);
        }
    }

    private final Config cfg;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public Notifier(Config cfg) {
        this.cfg = cfg;
    }

    /**
     * Schickt die Nachricht über alle eingeschalteten Kanäle. Wirft nie; Fehler stehen im Ergebnis
     * und im Log, damit der Aufrufer sie z. B. im Lebenszeichen melden kann.
     */
    public Result send(String title, String message, Priority priority) {
        String body = message + "\n\nZeit: " + LocalDateTime.now().format(TS);
        LOGGER.info("{} | {}", title, message.replace("\n", " | "));

        List<String> failures = new ArrayList<>();
        int attempted = 0;
        if (cfg.bool("pushover.enabled", true)) {
            attempted++;
            try {
                pushover(title, body, priority);
            } catch (Exception e) {
                LOGGER.error("Pushover fehlgeschlagen: {}", e.toString());
                failures.add("Pushover: " + e.getMessage());
            }
        }
        if (cfg.bool("mail.enabled", true)) {
            attempted++;
            try {
                mail("[SysMon] " + title, body);
            } catch (Exception e) {
                LOGGER.error("Mail fehlgeschlagen: {}", e.toString());
                failures.add("Mail: " + e.getMessage());
            }
        }
        return new Result(attempted, List.copyOf(failures));
    }

    // ------------------------------------------------------------------ Pushover

    private void pushover(String title, String message, Priority priority) throws IOException, InterruptedException {
        String prio = switch (priority) {
            case HIGH -> cfg.str("pushover.priority.high", "1");
            case NORMAL -> cfg.str("pushover.priority.normal", "0");
            case LOW -> cfg.str("pushover.priority.low", "-1");
        };

        var form = new LinkedHashMap<String, String>();
        form.put("token", cfg.str("pushover.token", ""));
        form.put("user", cfg.str("pushover.user", ""));
        form.put("title", title);
        form.put("message", message);
        form.put("priority", prio);
        if (prio.equals("2")) { // Notfall-Priorität: wiederholt, bis bestätigt
            form.put("retry", "300");
            form.put("expire", "3600");
        }
        String device = cfg.str("pushover.device", "");
        if (!device.isEmpty()) {
            form.put("device", device);
        }

        String encoded = form.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        var req = HttpRequest.newBuilder(URI.create("https://api.pushover.net/1/messages.json"))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(encoded))
                .build();
        var res = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200) {
            throw new IOException("HTTP " + res.statusCode() + ": " + res.body());
        }
    }

    // ------------------------------------------------------------------ E-Mail

    /** Minimaler SMTP-Client: STARTTLS (587), SSL (465) oder unverschlüsselt (none), AUTH LOGIN. */
    private void mail(String subject, String body) throws IOException {
        String host = cfg.str("mail.smtp.host", "");
        int port = cfg.integer("mail.smtp.port", 587);
        String security = cfg.str("mail.smtp.security", "starttls").toLowerCase(Locale.ROOT);
        String user = cfg.str("mail.smtp.user", "");
        String pass = cfg.raw("mail.smtp.password", "");
        String from = cfg.str("mail.from", user);
        List<String> to = cfg.list("mail.to");
        if (host.isEmpty() || to.isEmpty()) {
            throw new IOException("mail.smtp.host / mail.to fehlen");
        }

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
                smtp.secret(b64(user), 334);
                smtp.secret(b64(pass), 235);
            }
            smtp.cmd("MAIL FROM:<" + from + ">", 250);
            for (String rcpt : to) {
                smtp.cmd("RCPT TO:<" + rcpt + ">", 250, 251);
            }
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
            smtp.secret(msg, 250); // Inhalt nicht ins Debug-Log
            smtp.cmd("QUIT", 221);
        } finally {
            s.close();
        }
    }

    /** Baut eine TLS-Verbindung auf (neu oder per STARTTLS-Upgrade) und prüft das Zertifikat gegen den Hostnamen. */
    private static Socket tls(Socket plain, String host, int port) throws IOException {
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

    private static final class Smtp {
        private final BufferedReader in;
        private final Writer out;

        Smtp(Socket s) throws IOException {
            in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            out = new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8);
        }

        void cmd(String line, int... ok) throws IOException {
            LOGGER.debug("SMTP > {}", line);
            send(line, ok);
        }

        /** Wie cmd, aber der Inhalt (Zugangsdaten, Mailtext) erscheint nie im Log. */
        void secret(String line, int... ok) throws IOException {
            LOGGER.debug("SMTP > ***");
            send(line, ok);
        }

        private void send(String line, int... ok) throws IOException {
            out.write(line + "\r\n");
            out.flush();
            expect(ok);
        }

        void expect(int... ok) throws IOException {
            String line;
            do {
                line = in.readLine();
                if (line == null) {
                    throw new IOException("SMTP-Verbindung geschlossen");
                }
                LOGGER.debug("SMTP < {}", line);
            } while (line.length() > 3 && line.charAt(3) == '-'); // mehrzeilige Antwort
            int code = Integer.parseInt(line.substring(0, 3));
            for (int c : ok) {
                if (c == code) {
                    return;
                }
            }
            throw new IOException("SMTP: " + line);
        }
    }

    private static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }
}
