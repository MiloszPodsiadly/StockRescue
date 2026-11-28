package com.stockrescue.dataimports.application;

public final class CsvImportException extends RuntimeException {
    public enum Code {
        INVALID_ENCODING,
        INVALID_HEADER,
        DUPLICATE_HEADER,
        TOO_MANY_COLUMNS,
        INCONSISTENT_COLUMNS,
        FIELD_TOO_LONG,
        TOO_MANY_RECORDS,
        NO_DATA_RECORDS,
        INVALID_TEXT,
        PROCESSING_TIMEOUT,
        MALFORMED_CSV
    }

    private final Code code;
    private final int recordNumber;
    private final int physicalLine;

    public CsvImportException(Code code, int recordNumber, int physicalLine) {
        super("CSV input failed bounded structural validation");
        this.code = code;
        this.recordNumber = recordNumber;
        this.physicalLine = physicalLine;
    }

    public Code code() { return code; }
    public int recordNumber() { return recordNumber; }
    public int physicalLine() { return physicalLine; }
}
