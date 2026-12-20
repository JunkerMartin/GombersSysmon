package de.gombers.sysmon.server;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import de.gombers.sysmon.common.Config;
import de.gombers.sysmon.common.alive.StillAlive;
import de.gombers.sysmon.common.bindings.dto.AliveStatus;
import de.gombers.sysmon.common.bindings.dto.AliveType;
import de.gombers.sysmon.common.bindings.dto.ErrorType;
import de.gombers.sysmon.common.bindings.dto.FailureTypeType;
import de.gombers.sysmon.common.notify.Notifier;
import de.gombers.sysmon.common.notify.Notifier.Priority;

/**
 * Ein Prüflauf: alle Quellen abfragen, Fehler sammeln, über den {@link AlertTracker}
 * entscheiden, was gemeldet wird, und das Ergebnis als Lebenszeichen bereitstellen.
 *
 * <p>Das Lebenszeichen ({@link #alive()}) fragt der Watcher über /alive ab:
 * <ul>
 * <li>Zeitstempel = Ende des letzten Prüflaufs. Bleibt er stehen, hängt oder fehlt die Prüfschleife.</li>
 * <li>Status ERROR = der Lauf ist abgebrochen oder keine Nachricht konnte zugestellt werden.
 *     Gefundene Fehler (Platte voll …) sind dagegen kein ERROR – die meldet der Server selbst.</li>
 * </ul>
 */
public final class Monitor {

    private static final Logger LOGGER = LoggerFactory.getLogger(Monitor.class);
    public static final String MODULE = "sysmon-server";

    /** Versand – im Betrieb {@link Notifier#send}, in Tests ersetzbar. */
    @FunctionalInterface
    public interface Sender {
        Notifier.Result send(String title, String message, Priority priority);
    }

    private final List<SourceAnalyzer> sources;
    private final Sender sender;
    private final AlertTracker tracker;
    private final String host;
    private final boolean sendRecovery;

    private volatile AliveType alive = StillAlive.of(MODULE, AliveStatus.OK, "gestartet, noch kein Prüflauf");

    public Monitor(Config cfg, List<SourceAnalyzer> sources, Sender sender, String host) {
        this.sources = List.copyOf(sources);
        this.sender = sender;
        this.host = host;
        this.sendRecovery = cfg.bool("alert.send.recovery", true);
        this.tracker = new AlertTracker(
                cfg.minutes("alert.repeat.minutes", 60),
                cfg.integer("alert.clear.after.checks", 3));
    }

    /** Fragt alle Quellen ab. Eine fehlerhafte Quelle wird zum FAILED-Fehler, die anderen laufen weiter. */
    public List<ErrorType> collect() {
        List<ErrorType> errors = new ArrayList<>();
        for (SourceAnalyzer s : sources) {
            try {
                errors.addAll(s.check());
            } catch (Exception e) {
                LOGGER.error("Quelle {} fehlgeschlagen", s.name(), e);
                errors.add(Errors.failed("source." + s.name(), FailureTypeType.PROGRAM,
                        "Prüfung fehlgeschlagen: " + e));
            }
        }
        return errors;
    }

    /** Ein kompletter Lauf. Wirft nie – sonst würde der Scheduler die Wiederholung stillschweigend einstellen. */
    public void runOnce() {
        try {
            List<ErrorType> errors = collect();
            AlertTracker.Decision d = tracker.update(errors, Instant.now());
            List<String> problems = new ArrayList<>();

            if (!d.alarm().isEmpty()) {
                Notifier.Result r = sender.send(alarmTitle(d.alarm()), alarmBody(d.alarm(), d.newKeys()), Priority.NORMAL);
                if (!r.anyDelivered()) {
                    tracker.retryNextRun();
                }
                if (!r.ok()) {
                    problems.add("Benachrichtigung fehlgeschlagen: " + r);
                }
            }
            if (!d.recovered().isEmpty() && sendRecovery) {
                Notifier.Result r = sender.send("Wieder OK: " + host, lines(d.recovered(), Set.of()), Priority.LOW);
                if (!r.ok()) {
                    problems.add("Entwarnung fehlgeschlagen: " + r);
                }
            }

            alive = problems.isEmpty()
                    ? StillAlive.of(MODULE, AliveStatus.OK, errors.isEmpty() ? null : errors.size() + " Fehler aktiv")
                    : StillAlive.of(MODULE, AliveStatus.ERROR, String.join("; ", problems));
        } catch (Throwable t) {
            LOGGER.error("Prüflauf abgebrochen", t);
            alive = StillAlive.of(MODULE, AliveStatus.ERROR, "Prüflauf abgebrochen: " + t);
        }
    }

    /** Lebenszeichen des letzten Laufs. */
    public AliveType alive() {
        return alive;
    }

    public List<SourceAnalyzer> sources() {
        return sources;
    }

    // ------------------------------------------------------------------ Texte

    private String alarmTitle(List<ErrorType> errors) {
        return errors.size() == 1
                ? "Problem auf " + host
                : errors.size() + " Probleme auf " + host;
    }

    private static String alarmBody(List<ErrorType> errors, Set<String> newKeys) {
        return lines(errors, newKeys);
    }

    private static String lines(List<ErrorType> errors, Set<String> newKeys) {
        StringBuilder sb = new StringBuilder();
        for (ErrorType e : errors) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(newKeys.contains(e.getKey()) ? "NEU – " : "• ").append(Errors.describe(e));
        }
        return sb.toString();
    }
}
