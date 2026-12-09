package com.example.workflowanalytics.metrics;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.example.workflowanalytics.lake.LakeFile;
import com.example.workflowanalytics.lake.LakeStore;
import com.example.workflowanalytics.parquet.ParquetCodec;

import org.apache.avro.generic.GenericRecord;
import org.springframework.stereotype.Component;

/**
 * Sizes the lake on request: every file's size from a listing, and the rows of each reporting day file.
 * A day file is read once and its figures kept until the file changes, so a request reads only the days
 * that were compacted since the last one. Keeping every event time in memory suits a PoC, not production.
 */
@Component
public class LakeMetrics {

    private static final Pattern DAY_FILE = Pattern.compile("reporting/domain=([^/]+)/eventDate=([^/]+)/part-[^/]+\\.parquet");

    /** One reporting file: one partition's events for a domain and day. */
    public record DayFile(String domain, String eventDate, long bytes, long[] eventTimes, Set<String> workflows) {
    }

    public record Snapshot(List<LakeFile> files, List<DayFile> dayFiles) {
    }

    private record Cached(LakeFile file, DayFile day) {
    }

    private final LakeStore lake;
    private final ParquetCodec codec;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    public LakeMetrics(LakeStore lake, ParquetCodec codec) {
        this.lake = lake;
        this.codec = codec;
    }

    public synchronized Snapshot snapshot() {
        List<LakeFile> files = lake.files("");
        List<DayFile> days = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (LakeFile file : files) {
            Matcher m = DAY_FILE.matcher(file.path());
            if (!m.matches()) {
                continue;
            }
            seen.add(file.path());
            Cached cached = cache.get(file.path());
            if (cached == null || !cached.file().equals(file)) {
                cached = new Cached(file, read(file, m.group(1), m.group(2)));
                cache.put(file.path(), cached);
            }
            days.add(cached.day());
        }
        cache.keySet().retainAll(seen);
        return new Snapshot(files, days);
    }

    private DayFile read(LakeFile file, String domain, String eventDate) {
        List<GenericRecord> rows = codec.read(lake.read(file.path()));
        long[] times = new long[rows.size()];
        Set<String> workflows = new HashSet<>();
        for (int i = 0; i < times.length; i++) {
            times[i] = (Long) rows.get(i).get("eventTimestamp");
            workflows.add(rows.get(i).get("controlRecordId").toString());
        }
        return new DayFile(domain, eventDate, file.size(), times, workflows);
    }
}
