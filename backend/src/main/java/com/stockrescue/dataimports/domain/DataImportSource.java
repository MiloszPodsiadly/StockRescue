package com.stockrescue.dataimports.domain;

import java.util.UUID;

public record DataImportSource(UUID id, UUID organizationId, UUID storeId, String key, Kind kind, String displayName) {
    public enum Kind { POS, ERP, SPREADSHEET, MANUAL_EXPORT, OTHER }
}
