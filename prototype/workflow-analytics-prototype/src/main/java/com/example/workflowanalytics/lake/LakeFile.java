package com.example.workflowanalytics.lake;

import java.time.Instant;

/** One file in the lake: its lake-relative path, its size in bytes and when it was last written. */
public record LakeFile(String path, long size, Instant lastModified) {
}
