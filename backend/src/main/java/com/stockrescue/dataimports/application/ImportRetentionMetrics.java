package com.stockrescue.dataimports.application;

import java.util.concurrent.atomic.AtomicLong;

import com.stockrescue.dataimports.persistence.ImportRetentionRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/** Import retention metrics deliberately avoid tenant, run, source and file labels. */
@Component
public final class ImportRetentionMetrics {
    private final Counter expiredRuns;
    private final Counter purgedFiles;
    private final Counter purgedStagingRows;
    private final Counter purgedPreviewRows;
    private final AtomicLong backlogRows = new AtomicLong();
    private final AtomicLong oldestBacklogAgeSeconds = new AtomicLong();
    private final AtomicLong previewPayloadBytes = new AtomicLong();
    private final AtomicLong durableEvidenceBytes = new AtomicLong();

    public ImportRetentionMetrics(MeterRegistry registry) {
        expiredRuns = Counter.builder("stockrescue.data-import.retention.expired-runs").register(registry);
        purgedFiles = Counter.builder("stockrescue.data-import.retention.purged-files").register(registry);
        purgedStagingRows = Counter.builder("stockrescue.data-import.retention.purged-staging-rows").register(registry);
        purgedPreviewRows = Counter.builder("stockrescue.data-import.retention.purged-preview-payload-rows").register(registry);
        Gauge.builder("stockrescue.data-import.retention.backlog-rows", backlogRows, AtomicLong::get).register(registry);
        Gauge.builder("stockrescue.data-import.retention.oldest-backlog-age-seconds", oldestBacklogAgeSeconds,
                AtomicLong::get).register(registry);
        Gauge.builder("stockrescue.data-import.storage.preview-payload-bytes", previewPayloadBytes, AtomicLong::get)
                .register(registry);
        Gauge.builder("stockrescue.data-import.storage.durable-evidence-bytes", durableEvidenceBytes, AtomicLong::get)
                .register(registry);
    }

    public void record(ImportRetentionRepository.BatchResult batch) {
        expiredRuns.increment(batch.expiredRuns());
        purgedFiles.increment(batch.purgedFiles());
        purgedStagingRows.increment(batch.purgedStagingRows());
        purgedPreviewRows.increment(batch.purgedPreviewRows());
    }

    public void refresh(ImportRetentionRepository.Backlog backlog) {
        backlogRows.set(backlog.eligibleRows());
        oldestBacklogAgeSeconds.set(backlog.oldestEligibleAgeSeconds());
        previewPayloadBytes.set(backlog.previewPayloadBytes());
        durableEvidenceBytes.set(backlog.durableEvidenceBytes());
    }
}
