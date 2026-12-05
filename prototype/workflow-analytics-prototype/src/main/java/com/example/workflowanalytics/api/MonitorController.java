package com.example.workflowanalytics.api;

import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.TreeMap;

import com.example.workflowanalytics.ingest.PartitionBatchPump;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.apache.camel.CamelContext;
import org.apache.camel.Route;
import org.apache.camel.api.management.ManagedCamelContext;
import org.apache.camel.api.management.mbean.ManagedRouteMBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only view of the Camel routes for the Angular monitor page: state, exchange counts and timings from
 * Camel's own management beans, plus the ingestion checkpoints. All figures count from when this app started.
 */
@RestController
@ConditionalOnWebApplication
@CrossOrigin(originPatterns = "${api.allowed-origin-pattern:http://localhost:[*]}")
public class MonitorController {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** What each route is for, and which of the three design routes it belongs to. */
    private static final Map<String, String[]> ROUTES = Map.of(
            "ingestion", new String[] { "1", "Ingestion", "One partition's batch of events to landing Parquet files" },
            "compaction", new String[] { "2", "Compaction", "Landing files to one deduplicated file per domain and day" },
            "compaction-days", new String[] { "2", "Compaction: days", "Compacts each domain and day that has landing files" },
            "compaction-schedule", new String[] { "2", "Compaction: timer", "Starts a compaction run on a schedule" },
            "reference", new String[] { "3", "Reference", "Workflow definitions to reference tables" },
            "reference-schedule", new String[] { "3", "Reference: timer", "Checks the definitions for changes on a schedule" });

    private final CamelContext camel;
    private final PartitionBatchPump pump;
    private final String lakeType;

    public MonitorController(CamelContext camel, PartitionBatchPump pump, @Value("${lake.type:local}") String lakeType) {
        this.camel = camel;
        this.pump = pump;
        this.lakeType = lakeType;
    }

    @GetMapping(value = "/api/monitor/routes", produces = MediaType.APPLICATION_JSON_VALUE)
    public String routes() {
        ManagedCamelContext managed = camel.getCamelContextExtension().getContextPlugin(ManagedCamelContext.class);

        ObjectNode out = JSON.createObjectNode();
        out.put("asOf", Instant.now().toString());
        out.put("camelVersion", camel.getVersion());
        out.put("uptimeMs", camel.getUptime().toMillis());
        out.put("lake", lakeType);

        ArrayNode routes = out.putArray("routes");
        for (Route route : camel.getRoutes()) {
            String id = route.getRouteId();
            String[] known = ROUTES.getOrDefault(id, new String[] { "", id, "" });
            ObjectNode r = routes.addObject();
            r.put("id", id);
            r.put("group", known[0]);
            r.put("name", known[1]);
            r.put("description", known[2]);
            r.put("from", route.getEndpoint().getEndpointBaseUri());
            r.put("state", camel.getRouteController().getRouteStatus(id).name());

            ManagedRouteMBean m = managed == null ? null : managed.getManagedRoute(id);
            r.put("statistics", m != null);
            if (m != null) {
                r.put("exchangesTotal", m.getExchangesTotal());
                r.put("exchangesCompleted", m.getExchangesCompleted());
                r.put("exchangesFailed", m.getExchangesFailed());
                r.put("exchangesInflight", m.getExchangesInflight());
                r.put("meanProcessingTimeMs", m.getMeanProcessingTime());
                r.put("maxProcessingTimeMs", m.getMaxProcessingTime());
                r.put("lastProcessingTimeMs", m.getLastProcessingTime());
                r.put("lastCompleted", iso(m.getLastExchangeCompletedTimestamp()));
                r.put("lastFailed", iso(m.getLastExchangeFailureTimestamp()));
            }
        }

        // Sequence number of the last event stored per partition, for partitions that delivered since start.
        ObjectNode checkpoints = out.putObject("checkpoints");
        new TreeMap<>(pump.checkpoints()).forEach((partition, sequence) -> checkpoints.put(String.valueOf(partition), sequence));
        return out.toString();
    }

    private static String iso(Date date) {
        return date == null ? null : date.toInstant().toString();
    }
}
