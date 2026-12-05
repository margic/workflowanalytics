package com.example.workflowanalytics.ingest;

import java.util.List;

public record ExtractResult(List<LandingFile> files, List<Reject> rejects) {
}
