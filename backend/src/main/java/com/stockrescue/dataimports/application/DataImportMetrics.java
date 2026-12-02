package com.stockrescue.dataimports.application;

import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;

import com.stockrescue.dataimports.persistence.ImportRunRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Bounded data-import measurements; never tag metrics with tenant, actor, run or file data. */
@Component
public final class DataImportMetrics {
    private final MeterRegistry registry;
    private final Map<Operation, Map<Outcome, Timer>> durations = new EnumMap<>(Operation.class);
    private final Map<RecoveryOperation, Counter> replays = new EnumMap<>(RecoveryOperation.class);

    public DataImportMetrics(MeterRegistry registry, ImportRunRepository runs) {
        this.registry = registry;
        for (var operation : Operation.values()) {
            var outcomes = new EnumMap<Outcome, Timer>(Outcome.class);
            for (var outcome : Outcome.values()) {
                outcomes.put(outcome, Timer.builder("stockrescue.data-import.processing.duration")
                        .tag("operation", operation.name().toLowerCase(Locale.ROOT))
                        .tag("outcome", outcome.name().toLowerCase(Locale.ROOT)).register(registry));
            }
            durations.put(operation, Map.copyOf(outcomes));
        }
        for (var operation : RecoveryOperation.values()) {
            replays.put(operation, Counter.builder("stockrescue.data-import.recovery.replays")
                    .tag("operation", operation.name().toLowerCase(Locale.ROOT)).register(registry));
        }
        Gauge.builder("stockrescue.data-import.activations.pending", runs, ImportRunRepository::pendingActivationCount)
                .register(registry);
    }

    public Timer.Sample start() {
        return Timer.start(registry);
    }

    public void finish(Timer.Sample sample, Operation operation, boolean succeeded) {
        afterTransactionCompletion(committed -> sample.stop(durations.get(operation)
                .get(succeeded && committed ? Outcome.SUCCESS : Outcome.FAILURE)));
    }

    public void replayed(RecoveryOperation operation) {
        afterTransactionCompletion(committed -> {
            if (committed) replays.get(operation).increment();
        });
    }

    private static void afterTransactionCompletion(java.util.function.Consumer<Boolean> action) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            action.accept(true);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                action.accept(status == TransactionSynchronization.STATUS_COMMITTED);
            }
        });
    }

    public enum Operation { PARSE, VALIDATE, ACTIVATE }
    public enum RecoveryOperation { UPLOAD, ACTIVATION, ABORT }
    private enum Outcome { SUCCESS, FAILURE }
}
