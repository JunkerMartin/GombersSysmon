package de.gombers.sysmon.server.sources;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import de.gombers.sysmon.common.Config;
import de.gombers.sysmon.server.Helper;
import de.gombers.sysmon.server.Metric;
import de.gombers.sysmon.server.MetricSource;

/** Belegung aller echten Dateisysteme (in %). Grenzwerte: disk.max, je Mountpoint disk.&lt;mount&gt;.max */
public class Storage extends MetricSource {

    private static final Logger LOGGER = LoggerFactory.getLogger(Storage.class);

    private final Set<String> types;
    private final Set<String> ignore;

    public Storage(Config cfg) {
        super(cfg);
        this.types = Set.copyOf(cfg.list("disk.fstypes").isEmpty()
                ? List.of("ext4", "ext3", "xfs", "btrfs", "zfs", "vfat", "exfat", "ntfs", "ntfs3", "f2fs")
                : cfg.list("disk.fstypes"));
        this.ignore = Set.copyOf(cfg.list("disk.ignore.mounts"));
    }

    @Override
    public String name() {
        return "storage";
    }

    @Override
    public List<Metric> measure() throws IOException {
        Set<String> seen = new HashSet<>();
        List<Metric> list = new ArrayList<>();

        for (String line : Files.readAllLines(Path.of("/proc/mounts"))) {
            String[] f = line.split(" ");
            if (f.length < 3) {
                continue;
            }
            String dev = f[0], mount = Helper.unescape(f[1]), type = f[2];
            if (!types.contains(type) || ignore.contains(mount) || mount.startsWith("/snap/") || !seen.add(dev)) {
                continue;
            }
            try {
                FileStore fs = Files.getFileStore(Path.of(mount));
                long total = fs.getTotalSpace();
                if (total == 0) {
                    continue;
                }
                long used = total - fs.getUnallocatedSpace();
                long usable = fs.getUsableSpace();
                double pct = 100.0 * used / (used + usable); // wie "df" (ohne reservierte Blöcke)
                list.add(new Metric("disk." + mount, pct, "%",
                        "Speicherplatz " + mount + " (" + dev + ", frei: " + Helper.human(usable) + ")"));
            } catch (IOException e) {
                LOGGER.warn("Kann {} nicht prüfen: {}", mount, e.getMessage());
            }
        }
        return list;
    }
}
