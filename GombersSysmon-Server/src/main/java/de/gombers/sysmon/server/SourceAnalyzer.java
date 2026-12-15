package de.gombers.sysmon.server;

import java.io.IOException;
import java.util.List;
import java.util.Properties;

public interface SourceAnalyzer {
	 List<Metric> analyze() throws IOException;
	 List<Metric> analyze(Properties cfg) throws IOException;
}
