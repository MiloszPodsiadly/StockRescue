package com.stockrescue.dataimports.domain;

public enum ImportRunStatus {
    UPLOADED,
    SCANNED,
    MAPPED,
    VALIDATING,
    VALIDATED,
    VALIDATED_WITH_WARNINGS,
    PREVIEWED,
    READY_TO_COMMIT,
    COMMITTING,
    COMMITTED,
    RECONCILED,
    DUPLICATE,
    REJECTED,
    FAILED_RECOVERABLE,
    FAILED_TERMINAL,
    ABORTED;

    public boolean terminal() {
        return this == RECONCILED || this == DUPLICATE || this == REJECTED || this == FAILED_TERMINAL || this == ABORTED
                || this == COMMITTED;
    }

    public boolean canBeRemapped() {
        return this == SCANNED || this == MAPPED || this == VALIDATED || this == VALIDATED_WITH_WARNINGS
                || this == PREVIEWED || this == READY_TO_COMMIT;
    }
}
