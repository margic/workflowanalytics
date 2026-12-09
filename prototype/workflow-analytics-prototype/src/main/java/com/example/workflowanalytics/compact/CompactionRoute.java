package com.example.workflowanalytics.compact;

import org.apache.camel.builder.RouteBuilder;
import org.springframework.stereotype.Component;

/**
 * Route 2: landing files to one deduplicated file per domain, day and partition.
 *
 * In:  direct:compact (fired by the timer when schedules are enabled)
 * Out: reporting/domain=…/eventDate=…/part-NN.parquet, one per Event Hubs partition
 */
@Component
public class CompactionRoute extends RouteBuilder {

    public static final String URI = "direct:compact";

    private final DayCompactor compactor;

    public CompactionRoute(DayCompactor compactor) {
        this.compactor = compactor;
    }

    @Override
    public void configure() {
        from(URI).routeId("compaction")
            .filter(method(compactor, "tryAcquire"))
                .doTry()
                    .to("direct:compactPendingDays")
                .doFinally()
                    .bean(compactor, "release")
                .end()
            .end();

        from("direct:compactPendingDays").routeId("compaction-days")
            .bean(compactor, "pendingDays")
            .split(body()).stopOnException()
                .bean(compactor, "compactDay").id("compactDay")
            .end();

        from("timer:compaction?period={{schedules.compaction.period}}").routeId("compaction-schedule")
            .autoStartup("{{schedules.enabled}}")
            .to(URI);
    }
}
