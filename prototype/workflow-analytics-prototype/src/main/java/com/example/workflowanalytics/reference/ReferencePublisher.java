package com.example.workflowanalytics.reference;

import java.nio.charset.StandardCharsets;

import com.example.workflowanalytics.lake.LakeStore;
import com.example.workflowanalytics.metadata.MetadataSnapshot;
import com.example.workflowanalytics.parquet.ParquetCodec;

import org.apache.camel.Exchange;
import org.springframework.stereotype.Component;

@Component
public class ReferencePublisher {

    static final String HASH_PATH = "reference/_metadata.sha256";

    private final LakeStore lake;
    private final ParquetCodec codec;

    public ReferencePublisher(LakeStore lake, ParquetCodec codec) {
        this.lake = lake;
        this.codec = codec;
    }

    /** True when the metadata differs from what the published tables were built from. */
    public boolean changed(Exchange exchange) {
        String hash = exchange.getMessage().getBody(MetadataSnapshot.class).hash();
        exchange.setProperty("metadataHash", hash);
        return !lake.exists(HASH_PATH) || !hash.equals(new String(lake.read(HASH_PATH), StandardCharsets.UTF_8));
    }

    public void write(ReferenceTable table) {
        lake.writeAtomic(table.path(), codec.write(table.schema(), table.rows()));
    }

    public void recordHash(Exchange exchange) {
        lake.writeAtomic(HASH_PATH, exchange.getProperty("metadataHash", String.class).getBytes(StandardCharsets.UTF_8));
    }
}
