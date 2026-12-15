package de.gombers.sysmon.server.sources;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

import de.gombers.sysmon.server.Helper;
import de.gombers.sysmon.server.Metric;
import de.gombers.sysmon.server.SourceAnalyzer;

public class Storage implements SourceAnalyzer{
	
	public List<Metric> analyze(Properties cfg) throws IOException {
	        Set<String> types = Helper.csv(cfg.getProperty("disk.fstypes", "ext4,ext3,xfs,btrfs,zfs,vfat,exfat,ntfs,ntfs3,f2fs"));
	        Set<String> ignore = Helper.csv(cfg.getProperty("disk.ignore.mounts", ""));
	        Set<String> seen = new HashSet<>();
	        List<Metric> list = new ArrayList<>();

	        for (String line : Files.readAllLines(Path.of("/proc/mounts"))) {
	            String[] f = line.split(" ");
	            if (f.length < 3) continue;
	            String dev = f[0], mount = Helper.unescape(f[1]), type = f[2];
	            if (!types.contains(type) || ignore.contains(mount) || mount.startsWith("/snap/") || !seen.add(dev)) continue;
	            try {
	                FileStore fs = Files.getFileStore(Path.of(mount));
	                long total = fs.getTotalSpace();
	                if (total == 0) continue;
	                long used = total - fs.getUnallocatedSpace();
	                long usable = fs.getUsableSpace();
	                double pct = 100.0 * used / (used + usable); // wie "df" (ohne reservierte Blöcke)
	                list.add(new Metric("disk." + mount, pct, "%",
	                        "Speicherplatz " + mount + " (" + dev + ", frei: " + Helper.human(usable) + ")"));
	            } catch (IOException e) {
	                System.err.println("Kann " + mount + " nicht prüfen: " + e.getMessage());
	            }
	        }
	        return list;
	    }

	@Override
	public List<Metric> analyze() throws IOException {
		// TODO Auto-generated method stub
		return null;
	}

	
}
