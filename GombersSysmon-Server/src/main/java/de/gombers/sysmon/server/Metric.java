package de.gombers.sysmon.server;

//Datei: Metric.java
import java.util.Locale;
public  record Metric(String key, double value, String unit, String label) {
    String line() {
    	String formattedValue = String.format(Locale.ROOT, "%.2f", value);
    	String formattedLabel = label.replace('\t', ' ');
    	return String.format("%s\t%s\t%s", key, formattedValue, formattedLabel);
    }
}
