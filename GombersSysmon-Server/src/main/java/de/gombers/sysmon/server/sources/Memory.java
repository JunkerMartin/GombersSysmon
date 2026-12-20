package de.gombers.sysmon.server.sources;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import de.gombers.sysmon.common.Config;
import de.gombers.sysmon.server.Helper;
import de.gombers.sysmon.server.Metric;
import de.gombers.sysmon.server.MetricSource;

/** RAM, Swap und virtueller Speicher gesamt (in % belegt). Grenzwerte: mem.ram.max, mem.swap.max, mem.virtual.max */
public class Memory extends MetricSource {

    public Memory(Config cfg) {
        super(cfg);
    }

    @Override
    public String name() {
        return "memory";
    }

    @Override
    public List<Metric> measure() throws IOException {
        Map<String, Long> mi = new HashMap<>();
        for (String line : Files.readAllLines(Path.of("/proc/meminfo"))) {
            String[] f = line.split("\\s+");
            if (f.length >= 2) {
                mi.put(f[0].replace(":", ""), Long.parseLong(f[1]));
            }
        }
        long total = mi.getOrDefault("MemTotal", 0L);
        long avail = mi.getOrDefault("MemAvailable", mi.getOrDefault("MemFree", 0L));
        long swapTotal = mi.getOrDefault("SwapTotal", 0L);
        long swapFree = mi.getOrDefault("SwapFree", 0L);

        List<Metric> list = new ArrayList<>();
        if (total > 0) {
            list.add(new Metric("mem.ram", 100.0 * (total - avail) / total, "%",
                    "RAM belegt (frei: " + Helper.human(avail * 1024) + ")"));
        }
        if (swapTotal > 0) {
            list.add(new Metric("mem.swap", 100.0 * (swapTotal - swapFree) / swapTotal, "%",
                    "Swap belegt (frei: " + Helper.human(swapFree * 1024) + ")"));
        }
        if (total + swapTotal > 0) {
            list.add(new Metric("mem.virtual",
                    100.0 * ((total - avail) + (swapTotal - swapFree)) / (total + swapTotal), "%",
                    "Virtueller Speicher (RAM+Swap) belegt"));
        }
        return list;
    }
}
