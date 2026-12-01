package com.stockrescue.dataimports.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import com.stockrescue.dataimports.persistence.ImportRetentionRepository;
import com.stockrescue.platform.audit.AuditWriter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ImportRetentionService {
    private static final int RUN_BATCH_SIZE = 100;
    private static final int FILE_BATCH_SIZE = 500;
    private static final int STAGING_BATCH_SIZE = 2_000;
    private static final int PREVIEW_PAYLOAD_BATCH_SIZE = 5_000;
    private static final int MAX_BATCHES = 20;
    private static final int MAX_INACTIVE_DAYS = 365;
    private static final Duration MAX_CYCLE_TIME = Duration.ofSeconds(30);
    private static final Duration MAX_BATCH_TIME = Duration.ofSeconds(5);

    private final ImportRetentionRepository retention;
    private final AuditWriter audit;
    private final ImportRetentionMetrics metrics;
    private final TransactionTemplate batchTransactions;
    private final Clock clock;
    private final int inactiveDays;
    private final int maximumBatches;
    private final Duration maximumCycleTime;

    public ImportRetentionService(ImportRetentionRepository retention, AuditWriter audit,
            ImportRetentionMetrics metrics, PlatformTransactionManager transactionManager, Clock clock,
            @Value("${stockrescue.data-import.retention.inactive-days:30}") int configuredInactiveDays,
            @Value("${stockrescue.data-import.retention.maximum-batches:20}") int configuredMaximumBatches,
            @Value("${stockrescue.data-import.retention.maximum-runtime:30s}") Duration configuredMaximumRuntime) {
        this.retention = retention;
        this.audit = audit;
        this.metrics = metrics;
        this.clock = clock;
        this.inactiveDays = Math.clamp(configuredInactiveDays, 1, MAX_INACTIVE_DAYS);
        this.maximumBatches = Math.clamp(configuredMaximumBatches, 1, MAX_BATCHES);
        this.maximumCycleTime = clampCycleTime(configuredMaximumRuntime);
        this.batchTransactions = new TransactionTemplate(transactionManager);
        this.batchTransactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.batchTransactions.setTimeout((int) MAX_BATCH_TIME.toSeconds());
    }

    @Scheduled(fixedDelayString = "${stockrescue.data-import.retention.fixed-delay:1m}")
    public void purgeExpired() {
        runCycle(clock.instant());
    }

    /** Runs one bounded retention cycle; the instant parameter also keeps expiry behavior deterministic in tests. */
    public int runCycle(Instant now) {
        Instant inactiveBefore = now.minus(Duration.ofDays(inactiveDays));
        Instant filesBefore = now.minus(Duration.ofDays(90));
        Instant stagingBefore = now.minus(Duration.ofDays(365));
        long deadline = System.nanoTime() + maximumCycleTime.toNanos();
        int changed = 0;
        for (int batchNumber = 0; batchNumber < maximumBatches && System.nanoTime() < deadline; batchNumber++) {
            var batch = batchTransactions.execute(status -> processBatch(inactiveBefore, filesBefore, stagingBefore, now));
            if (batch == null) break;
            metrics.record(batch);
            changed += batch.totalChanges();
            if (batch.totalChanges() == 0) break;
        }
        metrics.refresh(retention.backlog(inactiveBefore, inactiveDays, filesBefore, stagingBefore));
        return changed;
    }

    private ImportRetentionRepository.BatchResult processBatch(Instant inactiveBefore, Instant filesBefore,
            Instant stagingBefore, Instant now) {
        var inactiveRuns = retention.lockInactiveRuns(inactiveBefore, RUN_BATCH_SIZE);
        for (var run : inactiveRuns) {
            audit.systemSecurityChangeWithId(run.organizationId(), "data-import-run", run.id(),
                    "IMPORT_RUN_EXPIRED", Map.of("previousStatus", run.status(), "status", "ABORTED",
                            "failureCode", "IMPORT_RUN_EXPIRED", "inactiveDays", inactiveDays),
                    "Automatically aborted after the inactivity retention period");
            if (retention.expireInactiveRun(run, inactiveBefore) != 1) {
                throw new IllegalStateException("Locked inactive import run changed before expiry");
            }
        }
        int files = retention.purgeExpiredFiles(filesBefore, now, FILE_BATCH_SIZE);
        int stagingRows = retention.purgeExpiredStaging(stagingBefore, now, STAGING_BATCH_SIZE);
        var previewPayloadBatch = retention.lockExpiredPreviewPayload(stagingBefore, PREVIEW_PAYLOAD_BATCH_SIZE);
        for (var candidate : previewPayloadBatch) {
            audit.systemSecurityChangeWithId(candidate.organizationId(), "data-import-preview-retention",
                    candidate.organizationId(), "IMPORT_PREVIEW_PAYLOAD_PURGED",
                    Map.of("rows", candidate.rowCount(), "payloadBytes", candidate.payloadBytes()),
                    "Aged terminal preview resolution payload was compacted; immutable proof was retained");
        }
        var purgedPreviewPayload = retention.purgeExpiredPreviewPayload(stagingBefore, PREVIEW_PAYLOAD_BATCH_SIZE);
        if (!purgedPreviewPayload.equals(previewPayloadBatch)) {
            throw new IllegalStateException("Locked preview retention candidates changed before purge");
        }
        int previewRows = purgedPreviewPayload.stream().mapToInt(ImportRetentionRepository.PurgedPreviewPayload::rowCount)
                .sum();
        return new ImportRetentionRepository.BatchResult(inactiveRuns.size(), files, stagingRows, previewRows);
    }

    private static Duration clampCycleTime(Duration configured) {
        if (configured.compareTo(Duration.ofSeconds(1)) < 0) return Duration.ofSeconds(1);
        return configured.compareTo(MAX_CYCLE_TIME) > 0 ? MAX_CYCLE_TIME : configured;
    }
}
