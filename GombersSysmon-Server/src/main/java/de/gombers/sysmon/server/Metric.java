package de.gombers.sysmon.server;

//Datei: Metric.java
import java.util.Locale;
public  record Metric(String key, double value, String unit, String label) {
    String line() {
    	String formattedValue = String.format(Locale.ROOT, "%.2f", value);
    	String formattedLabel = label.replace('\t', ' ');
//    	return String.format("\t%s%s%s%s", key, formattedValue, unit formattedLabel);
    	return String.join("\t", key, formattedValue, unit, formattedLabel);
    }
}

