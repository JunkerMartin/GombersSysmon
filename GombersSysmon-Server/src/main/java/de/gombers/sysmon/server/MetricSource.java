package de.gombers.sysmon.server;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import de.gombers.sysmon.common.Config;
import de.gombers.sysmon.common.bindings.dto.ErrorType;

/**
 * Basis für Quellen, die Messwerte liefern und gegen einen Höchstwert prüfen.
 *
 * <p>Der Höchstwert wird vom speziellsten zum allgemeinsten Schlüssel gesucht:
 * <pre>
 * disk./mnt/backup.max → disk.max
 * temp.coretemp/Core 0.max → temp.coretemp.max → temp.max
 * mem.ram.max
 * </pre>
 * Ohne Höchstwert wird ein Messwert nur angezeigt (--once), aber nicht bewertet.
 */
public abstract class MetricSource implements SourceAnalyzer {

    protected final Config cfg;

    protected MetricSource(Config cfg) {
        this.cfg = cfg;
    }

    /** Liefert die aktuellen Messwerte. */
    public abstract List<Metric> measure() throws IOException;

    @Override
    public List<ErrorType> check() throws IOException {
        List<ErrorType> errors = new ArrayList<>();
        for (Metric m : measure()) {
            Double max = maxFor(m.key());
            if (max != null && m.value() > max) {
                errors.add(Errors.threshold(m, max));
            }
        }
        return errors;
    }

    /** Höchstwert für einen Messwert oder null, wenn er nicht bewertet wird. */
    public Double maxFor(String key) {
        if (key.startsWith("temp.") && ignoredSensor(key)) {
            return null;
        }
        List<String> candidates = new ArrayList<>(List.of(key));
        if (key.startsWith("temp.")) {
            if (key.contains("/")) {
                candidates.add(key.substring(0, key.indexOf('/'))); // ganzer Chip, z. B. temp.coretemp
            }
            candidates.add("temp");
        }
        if (key.startsWith("disk.")) {
            candidates.add("disk");
        }
        for (String c : candidates) {
            Double v = cfg.dbl(c + ".max");
            if (v != null) {
                return v;
            }
        }
        return null;
    }

    private boolean ignoredSensor(String key) {
        for (String ign : cfg.list("temp.ignore")) {
            String i = "temp." + ign;
            if (key.equals(i) || key.startsWith(i + "/")) {
                return true;
            }
        }
        return false;
    }
}
