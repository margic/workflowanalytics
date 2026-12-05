package com.example.workflowanalytics;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import com.example.workflowanalytics.ingest.PartitionEvent;

import org.apache.camel.builder.AdviceWith;
import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;

/** The route is advised to fail, so this class gets its own application context. */
@DirtiesContext
class DeliveryGuaranteeTest extends RouteTestBase {

    @Test
    void aStorageFailureLeavesTheCheckpointAndAReplayLosesAndDuplicatesNothing() throws Exception {
        // Fail the second landing write once: the batch is then only partly stored.
        AtomicInteger writes = new AtomicInteger();
        AdviceWith.adviceWith(camel, "ingestion", route -> route.weaveById("writeLanding").before().process(e -> {
            if (writes.incrementAndGet() == 2) {
                throw new IOException("simulated storage outage");
            }
        }));

        List<PartitionEvent> events = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            events.add(new PartitionEvent(events.size(), loan("loan-" + i, "CR-L" + i, "APPLICATION_SUBMITTED", null,
                    "INTAKE", "2026-12-04T10:00:0" + i + "Z", loanVars())));
            events.add(new PartitionEvent(events.size(), account("acct-" + i, "CR-A" + i, "OPENING_REQUESTED", null,
                    "KYC", "2026-12-04T10:00:0" + i + "Z", accountVars())));
        }

        boolean stored = pump.deliver(9, events);

        assertThat(stored).isFalse();
        assertThat(pump.checkpoint(9)).as("checkpoint must not move when the upload failed").isEqualTo(-1);
        assertThat(lake.list("landing")).as("one of the two files was written before the failure").hasSize(1);

        // The listener redelivers from the checkpoint; this time storage works.
        pump.drain(9, events, 100, 3);
        assertThat(pump.checkpoint(9)).isEqualTo(7);
        assertThat(rows("landing")).hasSize(8);

        // A lost checkpoint (crash or rebalance) replays everything with different batch boundaries.
        pump.reset();
        pump.drain(9, events, 3, 3);
        assertThat(rows("landing")).as("replay creates duplicates in landing").hasSizeGreaterThan(8);

        compact();

        assertThat(rows("reporting")).extracting(r -> str(r, "eventId")).containsExactlyInAnyOrder(
                "loan-0", "loan-1", "loan-2", "loan-3", "acct-0", "acct-1", "acct-2", "acct-3");
        assertThat(lake.list("landing")).isEmpty();
    }
}
