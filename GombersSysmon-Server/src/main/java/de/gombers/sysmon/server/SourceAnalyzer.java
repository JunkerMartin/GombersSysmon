package de.gombers.sysmon.server;

import java.io.IOException;
import java.util.List;

public interface SourceAnalyzer {
	 List<Metric> analyze() throws IOException;
}
