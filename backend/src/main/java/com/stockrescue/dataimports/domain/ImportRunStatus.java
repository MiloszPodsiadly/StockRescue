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

    public boolean hasCompletedValidation(int validationRevision, ImportRunStatus retryStatus,
            boolean hasPreviewDigest, boolean validatedCurrentMapping) {
        if (validationRevision < 1) return false;
        return switch (this) {
            case VALIDATED, VALIDATED_WITH_WARNINGS, PREVIEWED, READY_TO_COMMIT, COMMITTING,
                    COMMITTED, RECONCILED, DUPLICATE -> true;
            case FAILED_RECOVERABLE -> retryStatus == VALIDATED || retryStatus == VALIDATED_WITH_WARNINGS
                    || retryStatus == PREVIEWED || retryStatus == READY_TO_COMMIT || retryStatus == COMMITTING;
            case FAILED_TERMINAL, ABORTED -> hasPreviewDigest || validatedCurrentMapping;
            default -> false;
        };
    }

    public boolean exposesCurrentPreview() {
        return this == PREVIEWED || this == READY_TO_COMMIT;
    }
}
