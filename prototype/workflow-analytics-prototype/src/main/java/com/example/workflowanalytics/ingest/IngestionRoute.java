package com.example.workflowanalytics.ingest;

import org.apache.camel.builder.RouteBuilder;
import org.springframework.stereotype.Component;

/**
 * Route 1: one partition's batch of events to landing files.
 *
 * The route is synchronous. The caller (the partition listener) checkpoints only after it returns
 * without an exception; any failure propagates so the batch is delivered again.
 *
 * In:  direct:ingestBatch, body = List of PartitionEvent, header partitionId
 * Out: landing/domain=…/eventDate=…/partition=NN/part-&lt;firstSeq&gt;-&lt;lastSeq&gt;.parquet
 */
@Component
public class IngestionRoute extends RouteBuilder {

    public static final String URI = "direct:ingestBatch";

    private final BatchExtractor extractor;
    private final LandingWriter writer;

    public IngestionRoute(BatchExtractor extractor, LandingWriter writer) {
        this.extractor = extractor;
        this.writer = writer;
    }

    @Override
    public void configure() {
        from(URI).routeId("ingestion")
            .bean(extractor, "extract").id("extract")
            .process(e -> {
                ExtractResult result = e.getMessage().getBody(ExtractResult.class);
                e.setProperty("rejects", result.rejects());
                e.getMessage().setBody(result.files());
            })
            .split(body()).stopOnException()
                .bean(writer, "write").id("writeLanding")
            .end()
            .bean(writer, "quarantine").id("writeQuarantine");
    }
}
