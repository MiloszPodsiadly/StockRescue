package com.stockrescue.dataimports.application;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.stockrescue.dataimports.domain.ImportDataset;

/** Dataset-specific bounds for imports that must activate atomically. */
@Component
public final class ImportCapacityPolicy {
    public static final int HARD_ORDINARY_ACTIVATION_LIMIT = 500;
    public static final int HARD_OPENING_POSITION_LIMIT = 2_000;

    private final int ordinaryActivationLimit;
    private final int openingPositionLimit;

    public ImportCapacityPolicy(
            @Value("${stockrescue.data-import.activation.max-records:500}") int ordinaryActivationLimit,
            @Value("${stockrescue.data-import.opening.max-positions:2000}") int openingPositionLimit) {
        this.ordinaryActivationLimit = Math.max(1,
                Math.min(HARD_ORDINARY_ACTIVATION_LIMIT, ordinaryActivationLimit));
        this.openingPositionLimit = Math.max(1,
                Math.min(HARD_OPENING_POSITION_LIMIT, openingPositionLimit));
    }

    public int maximumActivationRecords(ImportDataset dataset) {
        return dataset == ImportDataset.OPENING_STOCK ? openingPositionLimit : ordinaryActivationLimit;
    }

    public void requireWithinLimit(ImportDataset dataset, int recordCount) {
        if (recordCount < 0 || recordCount > maximumActivationRecords(dataset)) {
            throw new ImportFailure(ImportFailure.Kind.ACTIVATION_LIMIT);
        }
    }
}
