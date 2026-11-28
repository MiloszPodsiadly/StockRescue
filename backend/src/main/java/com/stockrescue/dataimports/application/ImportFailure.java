package com.stockrescue.dataimports.application;

public final class ImportFailure extends RuntimeException {
    public enum Kind { INVALID_INPUT, CONFLICT, TOO_LARGE, RATE_LIMITED, QUOTA_EXCEEDED, PROCESSING_TIMEOUT, VALIDATION_LIMIT, ACTIVATION_LIMIT }
    private final Kind kind;

    public ImportFailure(Kind kind) {
        super("Data import request could not be completed");
        this.kind = kind;
    }

    public Kind kind() { return kind; }
}
