package com.stockrescue.dataimports.application;

import com.stockrescue.dataimports.persistence.ImportRunRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DataImportMetricsTest {
    @Test
    void recordsBoundedProcessingAndRecoveryMeasurementsWithoutRequestIdentifiers() {
        var registry = new SimpleMeterRegistry();
        var runs = mock(ImportRunRepository.class);
        when(runs.pendingActivationCount()).thenReturn(3L);
        var metrics = new DataImportMetrics(registry, runs);

        var successfulParse = metrics.start();
        metrics.finish(successfulParse, DataImportMetrics.Operation.PARSE, true);
        var failedActivation = metrics.start();
        metrics.finish(failedActivation, DataImportMetrics.Operation.ACTIVATE, false);
        metrics.replayed(DataImportMetrics.RecoveryOperation.ACTIVATION);

        assertThat(registry.get("stockrescue.data-import.processing.duration")
                .tag("operation", "parse").tag("outcome", "success").timer().count()).isEqualTo(1);
        assertThat(registry.get("stockrescue.data-import.processing.duration")
                .tag("operation", "activate").tag("outcome", "failure").timer().count()).isEqualTo(1);
        assertThat(registry.get("stockrescue.data-import.recovery.replays")
                .tag("operation", "activation").counter().count()).isEqualTo(1);
        assertThat(registry.get("stockrescue.data-import.activations.pending").gauge().value()).isEqualTo(3);
        assertThat(registry.getMeters()).allSatisfy(meter -> assertThat(meter.getId().getTags())
                .allMatch(tag -> tag.getKey().equals("operation") || tag.getKey().equals("outcome")));
    }

    @Test
    void recordsSuccessfulProcessingAndReplayOnlyAfterTransactionCommit() {
        var registry = new SimpleMeterRegistry();
        var runs = mock(ImportRunRepository.class);
        var metrics = new DataImportMetrics(registry, runs);

        var sample = metrics.start();
        TransactionSynchronizationManager.initSynchronization();
        try {
            metrics.finish(sample, DataImportMetrics.Operation.ACTIVATE, true);
            metrics.replayed(DataImportMetrics.RecoveryOperation.ACTIVATION);
            assertThat(registry.get("stockrescue.data-import.processing.duration")
                    .tag("operation", "activate").tag("outcome", "success").timer().count()).isZero();
            assertThat(registry.get("stockrescue.data-import.recovery.replays")
                    .tag("operation", "activation").counter().count()).isZero();
            TransactionSynchronizationManager.getSynchronizations().forEach(
                    synchronization -> synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }

        assertThat(registry.get("stockrescue.data-import.processing.duration")
                .tag("operation", "activate").tag("outcome", "success").timer().count()).isZero();
        assertThat(registry.get("stockrescue.data-import.processing.duration")
                .tag("operation", "activate").tag("outcome", "failure").timer().count()).isEqualTo(1);
        assertThat(registry.get("stockrescue.data-import.recovery.replays")
                .tag("operation", "activation").counter().count()).isZero();

        var committedSample = metrics.start();
        TransactionSynchronizationManager.initSynchronization();
        try {
            metrics.finish(committedSample, DataImportMetrics.Operation.ACTIVATE, true);
            metrics.replayed(DataImportMetrics.RecoveryOperation.ACTIVATION);
            TransactionSynchronizationManager.getSynchronizations().forEach(
                    synchronization -> synchronization.afterCompletion(TransactionSynchronization.STATUS_COMMITTED));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
        assertThat(registry.get("stockrescue.data-import.processing.duration")
                .tag("operation", "activate").tag("outcome", "success").timer().count()).isEqualTo(1);
        assertThat(registry.get("stockrescue.data-import.recovery.replays")
                .tag("operation", "activation").counter().count()).isEqualTo(1);
    }
}
