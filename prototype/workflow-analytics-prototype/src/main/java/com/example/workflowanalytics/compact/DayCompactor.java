package com.example.workflowanalytics.compact;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.example.workflowanalytics.lake.LakeStore;
import com.example.workflowanalytics.parquet.ParquetCodec;
import com.example.workflowanalytics.parquet.SchemaFactory;

import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Merges one partition's landing files for a day (and that partition's existing day file) into one
 * deduplicated file. A partition has its own day file so that a run rewrites only the partitions that received
 * events, and each rewrite is small. An event always arrives on the same partition, because events are keyed
 * by controlRecordId, so removing duplicates within a partition is enough.
 */
@Component
public class DayCompactor {

    private static final Logger LOG = LoggerFactory.getLogger(DayCompactor.class);
    private static final Pattern LANDING = Pattern.compile("landing/domain=([^/]+)/eventDate=([^/]+)/partition=([^/]+)/.*\\.parquet");

    private final LakeStore lake;
    private final ParquetCodec codec;
    private final SchemaFactory schemas;
    private final AtomicBoolean running = new AtomicBoolean();

    public DayCompactor(LakeStore lake, ParquetCodec codec, SchemaFactory schemas) {
        this.lake = lake;
        this.codec = codec;
        this.schemas = schemas;
    }

    /** Only one compaction may run at a time. With several app instances this must become a distributed lock. */
    public boolean tryAcquire() {
        return running.compareAndSet(false, true);
    }

    public void release() {
        running.set(false);
    }

    /** Every domain, day and partition that has landing files waiting, including ones compacted before. */
    public List<DayKey> pendingDays() {
        Set<DayKey> days = new LinkedHashSet<>();
        for (String path : lake.list("landing")) {
            Matcher m = LANDING.matcher(path);
            if (m.matches()) {
                days.add(new DayKey(m.group(1), m.group(2), m.group(3)));
            }
        }
        return new ArrayList<>(days);
    }

    public void compactDay(DayKey day) {
        List<String> landingFiles = lake.list(day.landingPrefix()).stream().filter(p -> p.endsWith(".parquet")).toList();
        if (landingFiles.isEmpty()) {
            return;
        }
        // Current schema for the domain: files written before a column was added simply lack it.
        Schema schema = schemas.forDomain(day.domain());
        Map<String, GenericRecord> byEventId = new LinkedHashMap<>();
        int read = 0;
        List<String> sources = new ArrayList<>();
        if (lake.exists(day.reportingPath())) {
            sources.add(day.reportingPath());
        }
        sources.addAll(landingFiles);
        for (String source : sources) {
            for (GenericRecord row : codec.read(lake.read(source))) {
                read++;
                byEventId.putIfAbsent(row.get("eventId").toString(), conform(row, schema));
            }
        }
        List<GenericRecord> rows = new ArrayList<>(byEventId.values());
        rows.sort(Comparator.comparing((GenericRecord r) -> r.get("controlRecordId").toString())
                .thenComparing(r -> (Long) r.get("eventTimestamp"))
                .thenComparing(r -> r.get("eventId").toString()));

        lake.writeAtomic(day.reportingPath(), codec.write(schema, rows));
        // Delete only after the day file is published. If this step is interrupted, the next run merges the
        // same landing files again and the deduplication makes that harmless.
        landingFiles.forEach(lake::delete);
        LOG.info("Compacted {} {} partition {}: {} files, {} rows read, {} rows kept", day.domain(), day.eventDate(),
                day.partition(),
                landingFiles.size(), read, rows.size());
    }

    private static GenericRecord conform(GenericRecord row, Schema target) {
        GenericRecord out = new GenericData.Record(target);
        for (Schema.Field field : target.getFields()) {
            if (row.getSchema().getField(field.name()) != null) {
                Object value = row.get(field.name());
                out.put(field.name(), value instanceof CharSequence ? value.toString() : value);
            }
        }
        return out;
    }
}
