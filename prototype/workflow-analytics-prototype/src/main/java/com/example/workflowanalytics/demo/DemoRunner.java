package com.example.workflowanalytics.demo;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;

import com.example.workflowanalytics.compact.CompactionRoute;
import com.example.workflowanalytics.ingest.PartitionBatchPump;
import com.example.workflowanalytics.lake.LakeStore;
import com.example.workflowanalytics.metadata.DefinitionRegistry;
import com.example.workflowanalytics.parquet.ParquetCodec;
import com.example.workflowanalytics.reference.ReferenceRoute;

import org.apache.camel.ProducerTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** One-shot run of the whole pipeline on synthetic events, leaving the result in the lake folder. */
@Component
@ConditionalOnProperty(name = "demo.enabled", havingValue = "true")
public class DemoRunner implements ApplicationRunner {

    private static final Logger LOG = LoggerFactory.getLogger(DemoRunner.class);

    private final ProducerTemplate template;
    private final PartitionBatchPump pump;
    private final DefinitionRegistry registry;
    private final LakeStore lake;
    private final ParquetCodec codec;
    private final Clock clock;
    private final int workflows;
    private final int days;
    private final long seed;

    public DemoRunner(ProducerTemplate template, PartitionBatchPump pump, DefinitionRegistry registry, LakeStore lake,
            ParquetCodec codec, Clock clock, @Value("${demo.workflows}") int workflows, @Value("${demo.days}") int days,
            @Value("${demo.seed}") long seed) {
        this.template = template;
        this.pump = pump;
        this.registry = registry;
        this.lake = lake;
        this.codec = codec;
        this.clock = clock;
        this.workflows = workflows;
        this.days = days;
        this.seed = seed;
    }

    @Override
    public void run(ApplicationArguments args) {
        lake.deleteAll();
        template.sendBody(ReferenceRoute.URI, null);

        LocalDate firstDay = LocalDate.now(clock).minusDays(days);
        SyntheticProducer.Generated generated = new SyntheticProducer().generate(registry.metadata(),
                new SyntheticProducer.Options(workflows, firstDay, days, seed, 0.08, 5, 150));
        generated.byPartition().forEach((partition, events) -> pump.drain(partition, events, 200, 3));
        LOG.info("Ingested {} events for {} workflows across {} partitions", generated.totalEvents(),
                generated.workflows().size(), generated.byPartition().size());

        template.sendBody(CompactionRoute.URI, null);

        long rows = 0;
        List<String> dayFiles = lake.list("reporting");
        for (String file : dayFiles) {
            int count = codec.read(lake.read(file)).size();
            rows += count;
            LOG.info("  {}  {} rows", file, count);
        }
        LOG.info("Reporting: {} day files, {} rows (events sent: {})", dayFiles.size(), rows, generated.totalEvents());
        LOG.info("Reference: {}", lake.list("reference"));
        LOG.info("Landing files left: {}", lake.list("landing").size());
    }
}
