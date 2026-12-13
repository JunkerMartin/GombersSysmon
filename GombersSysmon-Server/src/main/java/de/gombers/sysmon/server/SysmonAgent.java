package de.gombers.sysmon.server;

import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

/**
 * SysmonAgent – läuft auf dem Ubuntu-Rechner und stellt Messwerte (RAM, Swap,
 * Speicherplatz, Temperaturen) per HTTP bereit. Bewertung und Alarmierung macht
 * der SysmonWatcher auf der Synology.
 *
 * Ausgabe von GET /metrics: eine Zeile je Messwert, Tab-getrennt:
 *   key  value  unit  label
 *
 * Aufruf: java -jar sysmon-agent.jar /etc/sysmon/agent.properties [--once]
 */
public class SysmonAgent {

    record Metric(String key, double value, String unit, String label) {
        String line() {
            return key + "\t" + String.format(Locale.ROOT, "%.2f", value) + "\t" + unit + "\t" + label.replace('\t', ' ');
        }
    }

    private final Properties cfg;

    SysmonAgent(Properties cfg) { this.cfg = cfg; }

    public static void main(String[] args) throws Exception {
        Properties p = new Properties();
        if (args.length > 0 && !args[0].startsWith("--")) {
            try (Reader r = Files.newBufferedReader(Path.of(args[0]), StandardCharsets.UTF_8)) { p.load(r); }
        }
        SysmonAgent agent = new SysmonAgent(p);

        if (Arrays.asList(args).contains("--once")) {
            agent.collect().forEach(m -> System.out.println(m.line()));
            return;
        }
        agent.serve();
    }

    void serve() throws IOException {
        String bind = cfg.getProperty("listen.address", "0.0.0.0");
        int port = Integer.parseInt(cfg.getProperty("listen.port", "9123"));
        byte[] token = cfg.getProperty("token", "").trim().getBytes(StandardCharsets.UTF_8);
        Set<String> allowed = csv(cfg.getProperty("allowed.clients", ""));
        if (token.length == 0) throw new IllegalStateException("token muss in der Konfiguration gesetzt sein");

        HttpServer server = HttpServer.create(new InetSocketAddress(bind, port), 0);
        server.createContext("/metrics", ex -> {
            try (ex) {
                String client = ex.getRemoteAddress().getAddress().getHostAddress();
                if (!allowed.isEmpty() && !allowed.contains(client)) { ex.sendResponseHeaders(403, -1); return; }
                byte[] sent = Optional.ofNullable(ex.getRequestHeaders().getFirst("X-Sysmon-Token")).orElse("")
                        .getBytes(StandardCharsets.UTF_8);
                if (!MessageDigest.isEqual(token, sent)) { ex.sendResponseHeaders(401, -1); return; }
                if (!"GET".equals(ex.getRequestMethod())) { ex.sendResponseHeaders(405, -1); return; }

                StringBuilder sb = new StringBuilder("host\t0\t-\t" + hostname() + "\n");
                for (Metric m : collect()) sb.append(m.line()).append('\n');
                byte[] body = sb.toString().getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
            } catch (Exception e) {
                System.err.println("Fehler bei Anfrage: " + e);
            }
        });
        server.setExecutor(Executors.newSingleThreadExecutor());
        server.start();
        System.out.println("SysmonAgent lauscht auf " + bind + ":" + port);
    }

    // ------------------------------------------------------------------ Messwerte

    List<Metric> collect() throws IOException {
        List<Metric> list = new ArrayList<>();
        list.addAll(memory());
        list.addAll(disks());
        list.addAll(temperatures());
        return list;
    }

    List<Metric> memory() throws IOException {
        Map<String, Long> mi = new HashMap<>();
        for (String line : Files.readAllLines(Path.of("/proc/meminfo"))) {
            String[] f = line.split("\\s+");
            if (f.length >= 2) mi.put(f[0].replace(":", ""), Long.parseLong(f[1]));
        }
        long total = mi.getOrDefault("MemTotal", 0L);
        long avail = mi.getOrDefault("MemAvailable", mi.getOrDefault("MemFree", 0L));
        long swapTotal = mi.getOrDefault("SwapTotal", 0L);
        long swapFree = mi.getOrDefault("SwapFree", 0L);

        List<Metric> list = new ArrayList<>();
        if (total > 0)
            list.add(new Metric("mem.ram", 100.0 * (total - avail) / total, "%",
                    "RAM belegt (frei: " + human(avail * 1024) + ")"));
        if (swapTotal > 0)
            list.add(new Metric("mem.swap", 100.0 * (swapTotal - swapFree) / swapTotal, "%",
                    "Swap belegt (frei: " + human(swapFree * 1024) + ")"));
        if (total + swapTotal > 0)
            list.add(new Metric("mem.virtual",
                    100.0 * ((total - avail) + (swapTotal - swapFree)) / (total + swapTotal), "%",
                    "Virtueller Speicher (RAM+Swap) belegt"));
        return list;
    }

    List<Metric> disks() throws IOException {
        Set<String> types = csv(cfg.getProperty("disk.fstypes", "ext4,ext3,xfs,btrfs,zfs,vfat,exfat,ntfs,ntfs3,f2fs"));
        Set<String> ignore = csv(cfg.getProperty("disk.ignore.mounts", ""));
        Set<String> seen = new HashSet<>();
        List<Metric> list = new ArrayList<>();

        for (String line : Files.readAllLines(Path.of("/proc/mounts"))) {
            String[] f = line.split(" ");
            if (f.length < 3) continue;
            String dev = f[0], mount = unescape(f[1]), type = f[2];
            if (!types.contains(type) || ignore.contains(mount) || mount.startsWith("/snap/") || !seen.add(dev)) continue;
            try {
                FileStore fs = Files.getFileStore(Path.of(mount));
                long total = fs.getTotalSpace();
                if (total == 0) continue;
                long used = total - fs.getUnallocatedSpace();
                long usable = fs.getUsableSpace();
                double pct = 100.0 * used / (used + usable); // wie "df" (ohne reservierte Blöcke)
                list.add(new Metric("disk." + mount, pct, "%",
                        "Speicherplatz " + mount + " (" + dev + ", frei: " + human(usable) + ")"));
            } catch (IOException e) {
                System.err.println("Kann " + mount + " nicht prüfen: " + e.getMessage());
            }
        }
        return list;
    }

    List<Metric> temperatures() throws IOException {
        List<Metric> list = new ArrayList<>();
        Path root = Path.of("/sys/class/hwmon");
        if (Files.isDirectory(root)) {
            try (Stream<Path> hws = Files.list(root)) {
                for (Path hw : hws.sorted().toList()) {
                    String chip = read(hw.resolve("name")).orElse(hw.getFileName().toString());
                    try (Stream<Path> files = Files.list(hw)) {
                        for (Path in : files.filter(x -> x.getFileName().toString().matches("temp\\d+_input")).sorted().toList()) {
                            String base = in.getFileName().toString().replace("_input", "");
                            String sensor = read(hw.resolve(base + "_label")).orElse(base);
                            Double c = milli(in);
                            if (c == null) continue;
                            String id = chip + "/" + sensor;
                            list.add(new Metric("temp." + id, c, "°C", "Temperatur " + id));
                        }
                    }
                }
            }
        }
        if (list.isEmpty()) { // Fallback: thermal_zone (VMs, ARM-Boards)
            Path tz = Path.of("/sys/class/thermal");
            if (Files.isDirectory(tz)) {
                try (Stream<Path> zones = Files.list(tz)) {
                    for (Path z : zones.filter(x -> x.getFileName().toString().startsWith("thermal_zone")).sorted().toList()) {
                        String type = read(z.resolve("type")).orElse(z.getFileName().toString());
                        Double c = milli(z.resolve("temp"));
                        if (c != null) list.add(new Metric("temp." + type, c, "°C", "Temperatur " + type));
                    }
                }
            }
        }
        return list;
    }

    // ------------------------------------------------------------------ Hilfsfunktionen

    static Double milli(Path p) {
        try {
            double c = Long.parseLong(read(p).orElse("")) / 1000.0;
            return (c > 0 && c < 150) ? c : null; // unbelegte / unplausible Sensoren ausblenden
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static Optional<String> read(Path p) {
        try { return Optional.of(Files.readString(p).trim()); } catch (IOException e) { return Optional.empty(); }
    }

    static Set<String> csv(String s) {
        Set<String> out = new HashSet<>();
        for (String t : s.split(",")) if (!t.isBlank()) out.add(t.trim());
        return out;
    }

    static String unescape(String s) {
        return s.replace("\\040", " ").replace("\\011", "\t").replace("\\134", "\\");
    }

    static String human(long bytes) {
        String[] u = {"B", "KB", "MB", "GB", "TB"};
        double v = bytes; int i = 0;
        while (v >= 1024 && i < u.length - 1) { v /= 1024; i++; }
        return String.format(Locale.GERMANY, "%.1f %s", v, u[i]);
    }

    static String hostname() {
        return read(Path.of("/etc/hostname")).orElse("unbekannt");
    }
}