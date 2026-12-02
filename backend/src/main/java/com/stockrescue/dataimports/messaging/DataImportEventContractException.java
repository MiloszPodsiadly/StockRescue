package com.stockrescue.dataimports.messaging;

import java.util.Set;

public final class DataImportEventContractException extends RuntimeException {
    private static final Set<String> PERMANENT=Set.of("MALFORMED_EVENT","UNSUPPORTED_SCHEMA_VERSION",
            "UNSUPPORTED_EVENT_TYPE","OUTBOX_CONTRACT_INVALID","TENANT_OR_AGGREGATE_MISMATCH",
            "DUPLICATE_PAYLOAD_MISMATCH");
    private final String code;

    public DataImportEventContractException(String code) { super(code); this.code=code; }
    public String code() { return code; }
    public boolean permanent() { return PERMANENT.contains(code); }
}
