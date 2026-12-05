package com.example.workflowanalytics;

/** Single-column join keys shared by the transition rows and the reference tables. */
public final class Keys {

    private Keys() {
    }

    public static String definition(String type, Integer version) {
        return type + "|" + (version == null ? "?" : version);
    }

    public static String state(String type, Integer version, String state) {
        return state == null ? null : definition(type, version) + "|" + state;
    }

    public static String transition(String type, Integer version, String from, String event, String to) {
        return definition(type, version) + "|" + (from == null ? "" : from) + "|" + event + "|" + to;
    }

    public static String outcome(String type, Integer version, String value) {
        return definition(type, version) + "|" + value;
    }
}
