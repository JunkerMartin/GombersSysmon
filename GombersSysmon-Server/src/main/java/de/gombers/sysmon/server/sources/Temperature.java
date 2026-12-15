package de.gombers.sysmon.server.sources;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Stream;

import de.gombers.sysmon.server.Helper;
import de.gombers.sysmon.server.Metric;
import de.gombers.sysmon.server.SourceAnalyzer;

public class Temperature implements SourceAnalyzer{

	@Override 
	public List<Metric> analyze() throws IOException {
		List<Metric> list = new ArrayList<>();
		Path root = Path.of("/sys/class/hwmon");
		if (Files.isDirectory(root)) {
			try (Stream<Path> hws = Files.list(root)) {
				for (Path hw : hws.sorted().toList()) {
					String chip = Helper.read(hw.resolve("name")).orElse(hw.getFileName().toString());
					try (Stream<Path> files = Files.list(hw)) {
						for (Path in : files.filter(x -> x.getFileName().toString().matches("temp\\d+_input")).sorted().toList()) {
							String base = in.getFileName().toString().replace("_input", "");
							String sensor = Helper.read(hw.resolve(base + "_label")).orElse(base);
							Double c = Helper.milli(in);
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
						String type = Helper.read(z.resolve("type")).orElse(z.getFileName().toString());
						Double c = Helper.milli(z.resolve("temp"));
						if (c != null) list.add(new Metric("temp." + type, c, "°C", "Temperatur " + type));
					}
				}
			}
		}
		return list;
	}

	@Override
	public List<Metric> analyze(Properties cfg) throws IOException {
		// TODO Auto-generated method stub
		return null;
	}

}
