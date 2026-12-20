package de.gombers.sysmon.common.alive;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import javax.xml.transform.stream.StreamSource;

import de.gombers.sysmon.common.UniversalMarshaller;
import de.gombers.sysmon.common.bindings.dto.AliveListType;
import de.gombers.sysmon.common.bindings.dto.AliveStatus;
import de.gombers.sysmon.common.bindings.dto.AliveType;
import jakarta.xml.bind.JAXBException;

/**
 * Lebenszeichen-Dateien (StillAlive.xml) schreiben und lesen.
 *
 * <p>Für überwachte Programme wie Sungrow: am Ende jedes Laufs
 * <pre>
 * StillAlive.append(Path.of("/opt/smarthome/sysmon/alive/sungrow.xml"), "sungrow", AliveStatus.OK, null);
 * </pre>
 * Die Datei wird dabei atomar ersetzt (erst temporäre Datei, dann umbenennen). Ein gleichzeitig
 * lesender Server sieht dadurch immer entweder die alte oder die neue Datei, nie eine halbe.
 * Es werden nur die letzten {@value #DEFAULT_KEEP} Einträge aufbewahrt, damit die Datei nicht wächst.
 */
public final class StillAlive {

    public static final int DEFAULT_KEEP = 20;

    private StillAlive() {
    }

    /** Erzeugt einen Eintrag mit aktuellem Zeitstempel. */
    public static AliveType of(String module, AliveStatus status, String msg) {
        AliveType a = new AliveType();
        a.setTimestamp(ZonedDateTime.now());
        a.setModule(module);
        a.setStatus(status);
        if (msg != null && !msg.isBlank()) {
            a.setMsg(msg);
        }
        return a;
    }

    /** Hängt einen Eintrag an und behält die letzten {@value #DEFAULT_KEEP}. */
    public static void append(Path file, String module, AliveStatus status, String msg) throws IOException {
        append(file, of(module, status, msg), DEFAULT_KEEP);
    }

    public static void append(Path file, AliveType entry, int keep) throws IOException {
        AliveListType list = new AliveListType();
        if (Files.exists(file)) {
            try {
                list.getAlives().addAll(read(file).getAlives());
            } catch (IOException e) {
                // kaputte Datei: neu anfangen statt für immer zu scheitern
            }
        }
        list.getAlives().add(entry);
        List<AliveType> all = list.getAlives();
        if (all.size() > keep) {
            List<AliveType> tail = new ArrayList<>(all.subList(all.size() - keep, all.size()));
            all.clear();
            all.addAll(tail);
        }
        writeAtomically(file, list);
    }

    /** Liest die Datei. Wirft IOException, wenn sie fehlt oder kein gültiges XML ist. */
    public static AliveListType read(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new IOException("Datei fehlt: " + file);
        }
        try {
            return UniversalMarshaller.getInstance().unmarshal(new StreamSource(file.toFile()), AliveListType.class);
        } catch (JAXBException | RuntimeException e) {
            throw new IOException("Datei nicht lesbar: " + file + " (" + e.getMessage() + ")", e);
        }
    }

    /** Jüngster Eintrag mit Zeitstempel. */
    public static Optional<AliveType> latest(AliveListType list) {
        return list.getAlives().stream()
                .filter(a -> a.getTimestamp() != null)
                .max(Comparator.comparing(a -> a.getTimestamp().toInstant()));
    }

    private static void writeAtomically(Path file, Object jaxbObject) throws IOException {
        Path dir = file.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, file.getFileName().toString(), ".tmp");
        try {
            // createTempFile legt die Datei mit 600 an – der Server läuft aber als eigener Benutzer und muss lesen dürfen
            try {
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-r--r--"));
            } catch (UnsupportedOperationException e) {
                // kein POSIX-Dateisystem (Windows) – dort egal
            }
            UniversalMarshaller.getInstance().marshal(jaxbObject, tmp.toFile());
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (JAXBException e) {
            throw new IOException("Schreiben fehlgeschlagen: " + file, e);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
