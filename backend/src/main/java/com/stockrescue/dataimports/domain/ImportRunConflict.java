package com.stockrescue.dataimports.domain;

public final class ImportRunConflict extends RuntimeException {
    public ImportRunConflict() {
        super("Import run changed concurrently");
    }
}
