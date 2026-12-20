package de.gombers.sysmon.server;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import de.gombers.sysmon.common.bindings.dto.ErrorType;

/**
 * Entscheidet, wann gemeldet wird – damit nicht jeder Prüflauf eine Nachricht erzeugt.
 *
 * <ul>
 * <li>Kommt ein neuer Fehler-Key dazu, wird sofort gemeldet (Sammelmeldung mit allen aktuellen Fehlern).</li>
 * <li>Bestehen Fehler weiter, wird erst nach {@code repeat} erneut erinnert.</li>
 * <li>Ein Fehler gilt erst als behoben, wenn er {@code clearAfter} Läufe in Folge fehlt.
 *     Ein Wert, der um die Grenze pendelt, erzeugt so keine Flut aus Alarm/Entwarnung.</li>
 * </ul>
 * Nicht thread-sicher; wird nur aus dem Prüf-Thread benutzt.
 */
public final class AlertTracker {

    /**
     * @param alarm     zu meldende Fehler (alle aktuellen) – leer, wenn nichts zu melden ist
     * @param newKeys   davon neu hinzugekommen
     * @param recovered behobene Fehler (letzter bekannter Stand)
     */
    public record Decision(List<ErrorType> alarm, Set<String> newKeys, List<ErrorType> recovered) {
        public boolean nothingToSend() {
            return alarm.isEmpty() && recovered.isEmpty();
        }
    }

    private final Duration repeat;
    private final int clearAfter;

    private final Map<String, ErrorType> active = new LinkedHashMap<>();
    private final Map<String, Integer> missing = new HashMap<>();
    private Instant lastAlarm = Instant.EPOCH;

    public AlertTracker(Duration repeat, int clearAfter) {
        this.repeat = repeat;
        this.clearAfter = Math.max(1, clearAfter);
    }

    public Decision update(List<ErrorType> errors, Instant now) {
        Map<String, ErrorType> current = new LinkedHashMap<>();
        for (ErrorType e : errors) {
            current.putIfAbsent(e.getKey(), e);
        }

        Set<String> newKeys = new LinkedHashSet<>();
        for (String key : current.keySet()) {
            if (!active.containsKey(key)) {
                newKeys.add(key);
            }
        }

        List<ErrorType> recovered = new ArrayList<>();
        for (Iterator<Map.Entry<String, ErrorType>> it = active.entrySet().iterator(); it.hasNext();) {
            Map.Entry<String, ErrorType> entry = it.next();
            if (current.containsKey(entry.getKey())) {
                continue;
            }
            int n = missing.merge(entry.getKey(), 1, Integer::sum);
            if (n >= clearAfter) {
                recovered.add(entry.getValue());
                missing.remove(entry.getKey());
                it.remove();
            }
        }

        for (Map.Entry<String, ErrorType> e : current.entrySet()) {
            missing.remove(e.getKey());
            active.put(e.getKey(), e.getValue());
        }

        boolean due = !current.isEmpty() && Duration.between(lastAlarm, now).compareTo(repeat) >= 0;
        boolean send = !newKeys.isEmpty() || due;
        if (send) {
            lastAlarm = now;
        }
        return new Decision(send ? List.copyOf(current.values()) : List.of(), newKeys, recovered);
    }

    /** Versand ist komplett fehlgeschlagen: im nächsten Lauf erneut versuchen. */
    public void retryNextRun() {
        lastAlarm = Instant.EPOCH;
    }
}
