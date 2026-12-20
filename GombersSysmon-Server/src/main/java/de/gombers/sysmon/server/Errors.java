package de.gombers.sysmon.server;

import java.time.ZonedDateTime;
import java.util.Locale;

import de.gombers.sysmon.common.bindings.dto.ErrorType;
import de.gombers.sysmon.common.bindings.dto.ErrorTypeType;
import de.gombers.sysmon.common.bindings.dto.FailureType;
import de.gombers.sysmon.common.bindings.dto.FailureTypeType;
import de.gombers.sysmon.common.bindings.dto.ThresholdType;
import de.gombers.sysmon.common.bindings.dto.ThresholdTypeType;

/** Erzeugt und beschreibt {@link ErrorType}-Objekte, damit die Quellen das nicht selbst tun müssen. */
public final class Errors {

    private Errors() {
    }

    /** Messwert liegt über seinem Höchstwert. */
    public static ErrorType threshold(Metric m, double max) {
        ThresholdType t = new ThresholdType();
        t.setThresholdType(ThresholdTypeType.MAXIMUM);
        t.setThreshold(max);
        t.setCurrent(m.value());
        t.setUnit(m.unit());
        t.setMsg(m.label());

        ErrorType e = base(m.key(), ErrorTypeType.THRESHOLD);
        e.setThresholdError(t);
        return e;
    }

    /** Ein Programm oder eine Prüfung ist fehlgeschlagen (PROGRAM) oder hat sich zu lange nicht gemeldet (TIME). */
    public static ErrorType failed(String key, FailureTypeType type, String msg) {
        FailureType f = new FailureType();
        f.setFailure(type);
        f.setMsg(msg);

        ErrorType e = base(key, ErrorTypeType.FAILED);
        e.setFailedError(f);
        return e;
    }

    /** Eine Zeile für Pushover/Mail. */
    public static String describe(ErrorType e) {
        if (e.getThresholdError() != null) {
            ThresholdType t = e.getThresholdError();
            return String.format(Locale.GERMANY, "%s: %.1f %s (Grenze %.0f %s)",
                    t.getMsg(), t.getCurrent(), t.getUnit(), t.getThreshold(), t.getUnit());
        }
        if (e.getFailedError() != null) {
            FailureType f = e.getFailedError();
            String what = f.getFailure() == FailureTypeType.TIME ? "läuft nicht" : "fehlgeschlagen";
            return e.getKey() + " " + what + ": " + f.getMsg();
        }
        return e.getKey();
    }

    private static ErrorType base(String key, ErrorTypeType type) {
        ErrorType e = new ErrorType();
        e.setKey(key);
        e.setError(type);
        e.setTimestamp(ZonedDateTime.now());
        return e;
    }
}
