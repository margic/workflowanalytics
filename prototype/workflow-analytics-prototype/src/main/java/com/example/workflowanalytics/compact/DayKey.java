package com.example.workflowanalytics.compact;

public record DayKey(String domain, String eventDate) {

    public String landingPrefix() {
        return "landing/domain=" + domain + "/eventDate=" + eventDate + "/";
    }

    public String reportingPath() {
        return "reporting/domain=" + domain + "/eventDate=" + eventDate + "/day.parquet";
    }
}
