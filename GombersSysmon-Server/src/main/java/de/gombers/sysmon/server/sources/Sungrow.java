package de.gombers.sysmon.server.sources;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.time.Duration;
import java.time.ZonedDateTime;

import de.gombers.sysmon.common.bindings.dto.AliveListType;
import de.gombers.sysmon.common.bindings.dto.AliveStatus;
import de.gombers.sysmon.common.bindings.dto.AliveType;
import de.gombers.sysmon.common.bindings.dto.ErrorType;
import de.gombers.sysmon.common.bindings.dto.FailureType;
import de.gombers.sysmon.common.bindings.dto.FailureTypeType;
import de.gombers.sysmon.server.Metric;
import de.gombers.sysmon.server.SourceAnalyzer;
import de.gombers.sysmon.server.UniversalMarshaller;

public class Sungrow implements SourceAnalyzer{

	private final String alivePath;

	public Sungrow() {
		this.alivePath="/opt/smarthome/sysmon/alive/sungrow.xml";
	}

	//	@Override 
	public List<ErrorType> analyze1() throws IOException {
		List<ErrorType> list = new ArrayList<>();

		ErrorType error = new ErrorType();
		error.setKey("Sungrow");
		error.setTimestamp(ZonedDateTime.now());
		FailureType failure = new FailureType();
		error.setFailedError(failure);

		Optional<AliveType> aliveEntryOptional = getLatestAliveMessage();
		if (aliveEntryOptional.isEmpty()) {
			return list;
		}

		ZonedDateTime timestamp = aliveEntryOptional.get().getTimestamp();
		AliveStatus status = aliveEntryOptional.get().getStatus();

		Duration duration = Duration.between(timestamp, ZonedDateTime.now());
		if (duration.toMinutes()>30L) {
			failure.setFailure(FailureTypeType.TIME);
			failure.setMsg(String.format("Last run of program was %s Minutes ago", duration.toMinutes()));
			list.add(error);
		} else if (status.equals(AliveStatus.ERROR)) {
			failure.setFailure(FailureTypeType.PROGRAM);
			failure.setMsg("Program run has failed for some reason. Check log");
			list.add(error);
		}

		return list;
	}

	private Optional<AliveType> getLatestAliveMessage() {
		File aliveXml = new File(alivePath);
		if (!aliveXml.exists()) {
			return Optional.empty();
		}

		Optional<AliveListType> aliveList = UniversalMarshaller.getInstance().unmarshal(aliveXml, AliveListType.class);
		if (aliveList.isEmpty()) {
			return Optional.empty();
		}

		return getLatestAliveMessage(aliveList.get());
	}

	private Optional<AliveType> getLatestAliveMessage(final AliveListType aliveList ) {
		Optional<AliveType> aliveType = aliveList.getAlives().stream()
				.filter(a -> a.getTimestamp() != null)
				.max(Comparator.comparing(a -> a.getTimestamp().toInstant()));

		return aliveType;

	}

	@Override
	public List<Metric> analyze() throws IOException {
		// TODO Auto-generated method stub
		return null;
	}

}
