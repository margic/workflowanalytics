package com.example.workflowanalytics.compact;

/** One domain, day and Event Hubs partition: the unit that is compacted into one reporting file. */
public record DayKey(String domain, String eventDate, String partition) {

    public String landingPrefix() {
        return "landing/domain=" + domain + "/eventDate=" + eventDate + "/partition=" + partition + "/";
    }

    public String reportingPath() {
        return "reporting/domain=" + domain + "/eventDate=" + eventDate + "/part-" + partition + ".parquet";
    }
}
