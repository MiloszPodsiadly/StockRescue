package com.stockrescue.saleshistory.domain;

public final class SalesHistoryFailure extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final Kind kind;

    public SalesHistoryFailure(Kind kind) {
        super("Historical observation command rejected");
        this.kind = kind;
    }

    public Kind kind() { return kind; }

    public enum Kind { INVALID_INPUT, CONFLICT, STALE_REFERENCE, DATE_NOT_CLOSED, SOURCE_IDENTITY_CONFLICT }
}
