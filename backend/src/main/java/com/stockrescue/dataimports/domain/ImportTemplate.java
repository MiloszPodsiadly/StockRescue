package com.stockrescue.dataimports.domain;

import java.util.List;

/** Versioned, explicit CSV contract shared by mapping, validation and preview. */
public enum ImportTemplate {
    STORES(List.of(
            required("external_store_id", Kind.IDENTIFIER), required("code", Kind.STORE_CODE),
            required("name", Kind.TEXT), required("timezone", Kind.TIME_ZONE),
            optional("address_line1", Kind.TEXT), optional("city", Kind.TEXT),
            optional("postal_code", Kind.TEXT), optional("country_code", Kind.COUNTRY_CODE))),
    PRODUCTS(List.of(
            required("sku", Kind.SKU), required("name", Kind.TEXT), required("base_unit", Kind.UNIT),
            required("date_marking_type", Kind.DATE_MARKING_TYPE), required("storage_category", Kind.STORAGE_CATEGORY),
            required("category", Kind.PRODUCT_CATEGORY),
            required("classification_profile", Kind.PRODUCT_PROFILE), required("classification_source_type", Kind.EVIDENCE_SOURCE),
            required("classification_evidence_reference", Kind.TEXT), required("classification_reason", Kind.TEXT),
            optional("gtin", Kind.GTIN))),
    LOTS(List.of(
            required("sku", Kind.SKU), required("manufacturer_lot", Kind.IDENTIFIER),
            required("date_label", Kind.DATE_LABEL), required("date_precision", Kind.DATE_PRECISION),
            required("date_marking_type", Kind.DATE_MARKING_TYPE), required("provenance", Kind.TEXT),
            required("identity_state", Kind.IDENTITY_STATE), optional("manufacturer_identity_key", Kind.TEXT),
            required("manufacturer_source", Kind.TEXT), optional("manufacturer_reference", Kind.TEXT),
            required("manufacturer_verified", Kind.BOOLEAN), required("date_source", Kind.TEXT),
            required("date_reference", Kind.TEXT), optional("supplier_name", Kind.TEXT),
            optional("supplier_reference", Kind.TEXT), optional("source_evidence_reference", Kind.TEXT))),
    OPENING_STOCK(List.of(
            required("store", Kind.IDENTIFIER), required("sku", Kind.SKU), required("lot", Kind.IDENTIFIER),
            optional("manufacturer_identity_key", Kind.TEXT), required("storage_location", Kind.IDENTIFIER),
            required("quantity", Kind.QUANTITY_EA),
            required("as_of_date", Kind.DATE), required("source_reference", Kind.TEXT, 200))),
    DAILY_SALES(List.of(
            required("store", Kind.IDENTIFIER), required("sku", Kind.SKU), required("local_date", Kind.DATE),
            required("sold_quantity", Kind.QUANTITY_EA), required("source_reference", Kind.TEXT, 256))),
    AVAILABILITY(List.of(
            required("store", Kind.IDENTIFIER), required("sku", Kind.SKU), required("local_date", Kind.DATE),
            required("in_stock_flag", Kind.BOOLEAN), required("source_reference", Kind.TEXT, 256)));

    public enum Kind {
        IDENTIFIER, STORE_CODE, TEXT, TIME_ZONE, COUNTRY_CODE, SKU, UNIT, DATE_MARKING_TYPE,
        PRODUCT_CATEGORY, TEMPERATURE_CLASS, STORAGE_CATEGORY, PRODUCT_PROFILE, EVIDENCE_SOURCE, GTIN, DATE_LABEL, DATE_PRECISION, IDENTITY_STATE,
        BOOLEAN, QUANTITY_EA, DATE
    }

    public record Field(String key, Kind kind, boolean required, int maximumLength) { }

    private final List<Field> fields;

    ImportTemplate(List<Field> fields) { this.fields = List.copyOf(fields); }

    public int schemaVersion() { return 1; }
    public List<Field> fields() { return fields; }
    public List<String> requiredFields() { return fields.stream().filter(Field::required).map(Field::key).toList(); }
    public List<String> optionalFields() { return fields.stream().filter(field -> !field.required()).map(Field::key).toList(); }
    public Field field(String key) { return fields.stream().filter(field -> field.key().equals(key)).findFirst().orElse(null); }

    private static Field required(String key, Kind kind) { return new Field(key, kind, true, defaultMaximumLength(key)); }
    private static Field required(String key, Kind kind, int maximumLength) {
        return new Field(key, kind, true, maximumLength);
    }
    private static Field optional(String key, Kind kind) { return new Field(key, kind, false, defaultMaximumLength(key)); }

    private static int defaultMaximumLength(String field) {
        return switch (field) {
            case "name", "supplier_name" -> 160;
            case "classification_reason" -> 500;
            case "sku" -> 64;
            case "gtin" -> 14;
            case "country_code" -> 2;
            case "manufacturer_lot", "manufacturer_source", "manufacturer_reference", "date_source", "date_reference",
                    "provenance", "supplier_reference", "source_evidence_reference", "source_reference" -> 256;
            case "manufacturer_identity_key" -> 200;
            case "store", "lot", "storage_location", "external_store_id" -> 256;
            default -> 4096;
        };
    }
}
