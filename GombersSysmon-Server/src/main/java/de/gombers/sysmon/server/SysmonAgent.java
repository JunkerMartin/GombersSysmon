package de.gombers.sysmon.server;

import com.sun.net.httpserver.HttpServer;

import de.gombers.sysmon.server.sources.Memory;
import de.gombers.sysmon.server.sources.Storage;
import de.gombers.sysmon.server.sources.Temperature;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.Executors;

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
	
	final Properties cfg;

	SysmonAgent(Properties cfg) { 
		this.cfg=cfg;
	}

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
		Set<String> allowed = Helper.csv(cfg.getProperty("allowed.clients", ""));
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

				StringBuilder sb = new StringBuilder("host\t0\t-\t" + Helper.hostname() + "\n");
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
		list.addAll(new Memory().analyze());
		list.addAll(new Storage(cfg).analyze());
		list.addAll(new Temperature().analyze());
		return list;
	}



}