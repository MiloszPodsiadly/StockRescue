package com.stockrescue.dataimports.domain;

/** Supported CSV business records; historical observations never post stock movements. */
public enum ImportDataset {
    STORES,
    PRODUCTS,
    LOTS,
    OPENING_STOCK,
    DAILY_SALES,
    AVAILABILITY
}
