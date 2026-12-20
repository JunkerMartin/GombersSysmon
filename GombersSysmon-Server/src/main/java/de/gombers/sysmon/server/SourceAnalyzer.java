package de.gombers.sysmon.server;

import java.io.IOException;
import java.util.List;

import de.gombers.sysmon.common.bindings.dto.ErrorType;

public interface SourceAnalyzer {
	 List<Metric> analyze() throws IOException;
	 List<ErrorType> analyze1() throws IOException;
}
