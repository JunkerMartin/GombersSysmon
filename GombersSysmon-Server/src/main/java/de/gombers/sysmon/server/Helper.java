package de.gombers.sysmon.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

public final class Helper {

	private Helper() {
	}

	public static Double milli(Path p) {
		try {
			double c = Long.parseLong(read(p).orElse("")) / 1000.0;
			return (c > 0 && c < 150) ? c : null; // unbelegte / unplausible Sensoren ausblenden
		} catch (NumberFormatException e) {
			return null;
		}
	}

	public static Optional<String> read(Path p) {
		try { return Optional.of(Files.readString(p).trim()); } catch (IOException e) { return Optional.empty(); }
	}

	public static Set<String> csv(String s) {
		Set<String> out = new HashSet<>();
		for (String t : s.split(",")) if (!t.isBlank()) out.add(t.trim());
		return out;
	}

	public static String unescape(String s) {
		return s.replace("\\040", " ").replace("\\011", "\t").replace("\\134", "\\");
	}

	public static String human(long bytes) {
		String[] u = {"B", "KB", "MB", "GB", "TB"};
		double v = bytes; int i = 0;
		while (v >= 1024 && i < u.length - 1) { v /= 1024; i++; }
		return String.format(Locale.GERMANY, "%.1f %s", v, u[i]);
	}

	public static String hostname() {
		return read(Path.of("/etc/hostname")).orElse("unbekannt");
	}

}
