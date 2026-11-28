package com.stockrescue.dataimports.application;

import com.stockrescue.dataimports.persistence.ImportRunRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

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
}
