package com.stockrescue.dataimports.application;

import java.util.List;
import java.util.Map;

import com.stockrescue.dataimports.domain.ImportDataset;
import com.stockrescue.dataimports.domain.ImportMapping;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ImportProcessingContractTest {
    private static final List<String> PRODUCT_HEADERS = List.of("sku", "name", "base_unit", "date_marking_type",
            "storage_category", "category", "classification_profile", "classification_source_type",
            "classification_evidence_reference", "classification_reason");

    @Test
    void requiresExplicitOneToOneHeaderMappingAndFormatSelection() {
        var request = mapping(PRODUCT_HEADERS.stream().map(header ->
                new ImportProcessingService.ColumnMapping(header, header, false)).toList(),
                ImportMapping.DateFormat.NONE, ImportMapping.QuantityFormat.NONE);
        var mapping = request.toMapping(PRODUCT_HEADERS);
        mapping.validate(ImportDataset.PRODUCTS, PRODUCT_HEADERS);

        var duplicatedTarget = mapping(List.of(
                new ImportProcessingService.ColumnMapping("sku", "sku", false),
                new ImportProcessingService.ColumnMapping("name", "sku", false)),
                ImportMapping.DateFormat.NONE, ImportMapping.QuantityFormat.NONE);
        assertThatThrownBy(() -> duplicatedTarget.toMapping(PRODUCT_HEADERS))
                .isInstanceOf(ImportFailure.class);

        var unselectedFormat = new ImportMapping(Map.of("sku", "sku", "name", "name", "base_unit", "base_unit",
                "date_marking_type", "date_marking_type", "storage_category", "storage_category", "category", "category",
                "classification_profile", "classification_profile", "classification_source_type", "classification_source_type",
                "classification_evidence_reference", "classification_evidence_reference", "classification_reason", "classification_reason"),
                java.util.Set.of(), ImportMapping.DateFormat.NONE, ImportMapping.QuantityFormat.INTEGER_EA);
        assertThatThrownBy(() -> unselectedFormat.validate(ImportDataset.PRODUCTS, PRODUCT_HEADERS))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void canonicalizationRejectsUnknownDatesFractionalUnitsAndMalformedLocalDates() {
        var canonicalizer = new ImportRowCanonicalizer();
        var productMapping = new ImportMapping(Map.of(
                "sku", "sku", "name", "name", "base_unit", "base_unit", "date_marking_type", "date_marking_type",
                "storage_category", "storage_category", "category", "category", "classification_profile", "classification_profile",
                "classification_source_type", "classification_source_type", "classification_evidence_reference", "evidence",
                "classification_reason", "reason"), java.util.Set.of(), ImportMapping.DateFormat.NONE,
                ImportMapping.QuantityFormat.NONE);
        var product = canonicalizer.canonicalize(ImportDataset.PRODUCTS, productMapping, Map.of(
                "sku", "milk-1", "name", "Milk", "base_unit", "EA", "date_marking_type", "UNKNOWN",
                "storage_category", "CHILLED", "category", "DAIRY", "classification_profile", "REFRIGERATION_REQUIRED",
                "classification_source_type", "SUPPLIER_DOCUMENT", "evidence", "supplier-sheet-1", "reason", "Reviewed"));
        assertThat(product.values().get("sku")).isEqualTo("MILK-1");
        assertThat(product.issues()).extracting(ImportRowCanonicalizer.Issue::code).contains("DATE_MARKING_TYPE_UNKNOWN");

        var salesMapping = new ImportMapping(Map.of("store", "store", "sku", "sku", "local_date", "date",
                "sold_quantity", "quantity", "source_reference", "reference"), java.util.Set.of(),
                ImportMapping.DateFormat.ISO_8601, ImportMapping.QuantityFormat.INTEGER_EA);
        var fractional = canonicalizer.canonicalize(ImportDataset.DAILY_SALES, salesMapping, Map.of(
                "store", "A", "sku", "milk-1", "date", "2026-11-31", "quantity", "1.5", "reference", "till-1"));
        assertThat(fractional.issues()).extracting(ImportRowCanonicalizer.Issue::field)
                .contains("local_date", "sold_quantity");

        var zero = canonicalizer.canonicalize(ImportDataset.DAILY_SALES, salesMapping, Map.of(
                "store", "A", "sku", "milk-1", "date", "2026-11-26", "quantity", "000", "reference", "till-2"));
        assertThat(zero.issues()).isEmpty();
        assertThat(zero.values().get("sold_quantity")).isEqualTo("0");
    }

    @Test
    void openingCountDistinguishesAnExplicitZeroFromAnAbsentOrInvalidQuantity() {
        var canonicalizer = new ImportRowCanonicalizer();
        var openingMapping = new ImportMapping(Map.of("store", "store", "sku", "sku", "lot", "lot",
                "storage_location", "location", "quantity", "quantity", "as_of_date", "date",
                "source_reference", "reference"), java.util.Set.of(), ImportMapping.DateFormat.ISO_8601,
                ImportMapping.QuantityFormat.INTEGER_EA);

        var zero = canonicalizer.canonicalize(ImportDataset.OPENING_STOCK, openingMapping, openingRow("0"));
        assertThat(zero.issues()).isEmpty();
        assertThat(zero.values().get("quantity")).isEqualTo("0");

        var absent = canonicalizer.canonicalize(ImportDataset.OPENING_STOCK, openingMapping, openingRow(" "));
        assertThat(absent.values()).doesNotContainKey("quantity");
        assertThat(absent.issues()).extracting(ImportRowCanonicalizer.Issue::code).contains("FIELD_REQUIRED");

        for (String quantity : List.of("-1", "0.5", "9223372036854775808")) {
            var invalid = canonicalizer.canonicalize(ImportDataset.OPENING_STOCK, openingMapping, openingRow(quantity));
            assertThat(invalid.values()).doesNotContainKey("quantity");
            assertThat(invalid.issues()).extracting(ImportRowCanonicalizer.Issue::field).contains("quantity");
        }
    }

    @Test
    void safeCsvNeutralizesFormulaPrefixesAfterWhitespaceAndControlCharacters() {
        assertThat(ImportProcessingService.csv("=1+1")).isEqualTo("\"'=1+1\"");
        assertThat(ImportProcessingService.csv("\t =1+1")).isEqualTo("\"'\t =1+1\"");
        assertThat(ImportProcessingService.csv("\u0000@SUM(A1:A2)")).isEqualTo("\"'\u0000@SUM(A1:A2)\"");
        assertThat(ImportProcessingService.csv("\u00a0=1+1")).isEqualTo("\"'\u00a0=1+1\"");
        assertThat(ImportProcessingService.csv("\ufeff=1+1")).isEqualTo("\"'\ufeff=1+1\"");
        assertThat(ImportProcessingService.csv("safe, value")).isEqualTo("\"safe, value\"");
    }

    private static ImportProcessingService.MappingRequest mapping(List<ImportProcessingService.ColumnMapping> columns,
            ImportMapping.DateFormat dateFormat, ImportMapping.QuantityFormat quantityFormat) {
        return new ImportProcessingService.MappingRequest(columns, dateFormat, quantityFormat);
    }

    private static Map<String, String> openingRow(String quantity) {
        return Map.of("store", "STORE-A", "sku", "BREAD-1", "lot", "LOT-1", "location", "A-01",
                "quantity", quantity, "date", "2026-11-26", "reference", "count:physical-row-1");
    }
}
