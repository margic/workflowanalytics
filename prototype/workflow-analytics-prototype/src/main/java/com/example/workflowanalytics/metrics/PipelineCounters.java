package com.example.workflowanalytics.metrics;

import java.util.concurrent.atomic.LongAdder;

import org.springframework.stereotype.Component;

/** Running totals since this app started. They reset on a restart; the lake and the hub hold the lasting figures. */
@Component
public class PipelineCounters {

    private final LongAdder ingestedEvents = new LongAdder();
    private final LongAdder ingestedBatches = new LongAdder();
    private final LongAdder storedDocuments = new LongAdder();
    private final LongAdder storedDocumentBytes = new LongAdder();

    /** A batch the ingestion route stored as landing files. */
    public void batchIngested(int events) {
        ingestedEvents.add(events);
        ingestedBatches.increment();
    }

    /** An event written to the operational log, with the size of its JSON body. */
    public void documentStored(int bodyBytes) {
        storedDocuments.increment();
        storedDocumentBytes.add(bodyBytes);
    }

    public long ingestedEvents() {
        return ingestedEvents.sum();
    }

    public long ingestedBatches() {
        return ingestedBatches.sum();
    }

    public long storedDocuments() {
        return storedDocuments.sum();
    }

    public long storedDocumentBytes() {
        return storedDocumentBytes.sum();
    }
}
