package de.gombers.sysmon.server;

import java.util.List;

import de.gombers.sysmon.common.bindings.dto.ErrorType;

/**
 * Eine überwachte Quelle (Speicher, Platten, Temperaturen, ein Programm über seine
 * Lebenszeichen-Datei, …). Die Quelle stellt ihre Fehler selbst fest.
 *
 * <p>Neue Quelle hinzufügen: Klasse schreiben, die dieses Interface implementiert
 * (für Messwerte mit Grenzwerten: von {@link MetricSource} ableiten), und in
 * {@link SysmonAgent#sources} eintragen.
 */
public interface SourceAnalyzer {

    /** Kurzer, stabiler Name für Log und Fehlerschlüssel, z. B. "memory". */
    String name();

    /**
     * Prüft die Quelle. Leere Liste = alles in Ordnung.
     * Darf werfen – der {@link Monitor} macht daraus einen FAILED-Fehler, die anderen Quellen laufen weiter.
     */
    List<ErrorType> check() throws Exception;
}
