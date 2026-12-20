package de.gombers.sysmon.common;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

/**
 * Typsicherer Zugriff auf eine .properties-Datei. Werte werden getrimmt,
 * leere Werte gelten als nicht gesetzt.
 */
public final class Config {

    private final Properties props;

    public Config(Properties props) {
        this.props = props;
    }

    /** Lädt die Datei als UTF-8. */
    public static Config load(Path file) throws IOException {
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            p.load(r);
        }
        return new Config(p);
    }

    public static Config empty() {
        return new Config(new Properties());
    }

    /** Roh-Wert ohne Trimmen – für Passwörter, in denen Leerzeichen Absicht sein könnten. */
    public String raw(String key, String def) {
        return props.getProperty(key, def);
    }

    public String str(String key, String def) {
        String v = props.getProperty(key);
        return v == null || v.isBlank() ? def : v.trim();
    }

    public boolean has(String key) {
        String v = props.getProperty(key);
        return v != null && !v.isBlank();
    }

    public int integer(String key, int def) {
        return has(key) ? Integer.parseInt(str(key, null)) : def;
    }

    public long lng(String key, long def) {
        return has(key) ? Long.parseLong(str(key, null)) : def;
    }

    /** null, wenn nicht gesetzt. */
    public Double dbl(String key) {
        return has(key) ? Double.valueOf(str(key, null)) : null;
    }

    public boolean bool(String key, boolean def) {
        return has(key) ? Boolean.parseBoolean(str(key, null)) : def;
    }

    public Duration minutes(String key, long def) {
        return Duration.ofMinutes(lng(key, def));
    }

    /** Komma-getrennte Liste, leere Einträge entfallen. */
    public List<String> list(String key) {
        return Arrays.stream(str(key, "").split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }
}
