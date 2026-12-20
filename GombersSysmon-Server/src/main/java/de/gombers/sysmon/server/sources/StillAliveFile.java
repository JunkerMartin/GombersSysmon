package de.gombers.sysmon.server.sources;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Optional;

import de.gombers.sysmon.common.Config;
import de.gombers.sysmon.common.alive.StillAlive;
import de.gombers.sysmon.common.bindings.dto.AliveListType;
import de.gombers.sysmon.common.bindings.dto.AliveStatus;
import de.gombers.sysmon.common.bindings.dto.AliveType;
import de.gombers.sysmon.common.bindings.dto.ErrorType;
import de.gombers.sysmon.common.bindings.dto.FailureTypeType;
import de.gombers.sysmon.server.Errors;
import de.gombers.sysmon.server.SourceAnalyzer;

/**
 * Überwacht ein Programm über seine Lebenszeichen-Datei (StillAlive.xml), z. B. die PV-Anlage Sungrow.
 *
 * <p>Konfiguration je Programm (Name frei wählbar, hier "sungrow"):
 * <pre>
 * stillalive.sources=sungrow
 * stillalive.sungrow.label=PV-Anlage Sungrow
 * stillalive.sungrow.file=/opt/smarthome/sysmon/alive/sungrow.xml
 * stillalive.sungrow.max.age.minutes=30
 * </pre>
 *
 * <p>Fehler:
 * <ul>
 * <li>TIME – Datei fehlt, ist leer oder der letzte Lauf ist älter als max.age.minutes</li>
 * <li>PROGRAM – letzter Lauf meldet ERROR (oder keinen Status), oder die Datei ist kein gültiges XML</li>
 * </ul>
 * Kein Lebenszeichen ist immer ein Fehler – nie "alles in Ordnung".
 */
public class StillAliveFile implements SourceAnalyzer {

    private final String name;
    private final String label;
    private final Path file;
    private final Duration maxAge;

    public StillAliveFile(String name, Config cfg) {
        String p = "stillalive." + name + ".";
        if (!cfg.has(p + "file")) {
            throw new IllegalArgumentException(p + "file fehlt in der Konfiguration");
        }
        this.name = name;
        this.label = cfg.str(p + "label", name);
        this.file = Path.of(cfg.str(p + "file", null));
        this.maxAge = cfg.minutes(p + "max.age.minutes", 30);
    }

    @Override
    public String name() {
        return "stillalive." + name;
    }

    @Override
    public List<ErrorType> check() throws InterruptedException {
        if (!Files.exists(file)) {
            return List.of(error(FailureTypeType.TIME, "kein Lebenszeichen – " + file + " fehlt"));
        }

        AliveListType list;
        try {
            list = StillAlive.read(file);
        } catch (IOException first) {
            // Schreibt das Programm die Datei nicht atomar, kann sie gerade halb sein: einmal kurz warten
            Thread.sleep(2_000);
            try {
                list = StillAlive.read(file);
            } catch (IOException second) {
                return List.of(error(FailureTypeType.PROGRAM, "Lebenszeichen nicht lesbar: " + second.getMessage()));
            }
        }

        Optional<AliveType> latest = StillAlive.latest(list);
        if (latest.isEmpty()) {
            return List.of(error(FailureTypeType.TIME, "Lebenszeichen-Datei enthält keinen Eintrag"));
        }

        AliveType a = latest.get();
        long minutes = Duration.between(a.getTimestamp(), ZonedDateTime.now()).toMinutes();
        if (minutes > maxAge.toMinutes()) {
            return List.of(error(FailureTypeType.TIME,
                    "letzter Lauf vor " + minutes + " Minuten (erlaubt: " + maxAge.toMinutes() + ")"));
        }
        if (a.getStatus() != AliveStatus.OK) {
            String why = a.getMsg() == null || a.getMsg().isBlank() ? "siehe Log des Programms" : a.getMsg();
            String status = a.getStatus() == null ? "ohne Status" : "mit Status " + a.getStatus();
            return List.of(error(FailureTypeType.PROGRAM, "letzter Lauf " + status + ": " + why));
        }
        return List.of();
    }

    private ErrorType error(FailureTypeType type, String msg) {
        return Errors.failed(label, type, msg);
    }
}
