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
    void lotImportIdentityIncludesManufacturerAndUsesCollisionSafeSourceKeys() {
        var first=Map.of("sku","SKU:LOT","manufacturer_lot","A","manufacturer_identity_key","registry:maker-a");
        var second=Map.of("sku","SKU:LOT","manufacturer_lot","A","manufacturer_identity_key","registry:maker-b");
        assertThat(ImportProcessingService.logicalIdentity(ImportDataset.LOTS,first,Map.of()))
                .isNotEqualTo(ImportProcessingService.logicalIdentity(ImportDataset.LOTS,second,Map.of()));
        assertThat(ImportActivationService.externalId(ImportDataset.LOTS,first))
                .isNotEqualTo(ImportActivationService.externalId(ImportDataset.LOTS,second));
        assertThat(ImportActivationService.externalId(ImportDataset.LOTS,first))
                .isEqualTo(ImportActivationService.externalId(ImportDataset.LOTS,first));

        var delimiterCollisionA=Map.of("sku","SKU:LOT","manufacturer_lot","A","manufacturer_identity_key","registry:maker");
        var delimiterCollisionB=Map.of("sku","SKU","manufacturer_lot","LOT:A","manufacturer_identity_key","registry:maker");
        assertThat(ImportActivationService.externalId(ImportDataset.LOTS,delimiterCollisionA))
                .isNotEqualTo(ImportActivationService.externalId(ImportDataset.LOTS,delimiterCollisionB));
    }

    @Test
    void openingIdentityUsesResolvedPhysicalPositionAndRequiresEveryCanonicalReference() {
        var evidence = Map.<String, Object>of("storeId", "store-id", "productId", "product-id",
                "lotId", "lot-id", "locationId", "location-id");
        var keyedRow = Map.of("store", "STORE-A", "sku", "BREAD-1", "lot", "LOT-1",
                "manufacturer_identity_key", "registry:maker", "storage_location", "A-01",
                "quantity", "25", "source_reference", "count:first");
        var aliasedZeroRow = Map.of("store", "store alias", "sku", "bread alias", "lot", "lot alias",
                "storage_location", "shelf alias", "quantity", "0", "source_reference", "count:second");

        String identity = ImportProcessingService.logicalIdentity(ImportDataset.OPENING_STOCK, keyedRow, evidence);
        assertThat(ImportProcessingService.logicalIdentity(ImportDataset.OPENING_STOCK, aliasedZeroRow, evidence))
                .isEqualTo(identity);
        assertThat(ImportProcessingService.logicalIdentity(ImportDataset.OPENING_STOCK, keyedRow,
                Map.of("storeId", "store-id", "productId", "product-id", "lotId", "other-lot-id",
                        "locationId", "location-id"))).isNotEqualTo(identity);
        assertThat(ImportProcessingService.logicalIdentity(ImportDataset.OPENING_STOCK, keyedRow,
                Map.of("storeId", "store-id", "productId", "product-id", "lotId", "lot-id",
                        "locationId", "other-location-id"))).isNotEqualTo(identity);
        assertThat(ImportProcessingService.logicalIdentity(ImportDataset.OPENING_STOCK, keyedRow,
                Map.of("storeId", "store-id", "productId", "product-id", "locationId", "location-id")))
                .isNull();
    }

    @Test
    void sourceReferenceLimitsFollowDatasetAndJavaStringLengthAfterNormalization() {
        var canonicalizer = new ImportRowCanonicalizer();
        var openingMapping = new ImportMapping(Map.of("store", "store", "sku", "sku", "lot", "lot",
                "storage_location", "location", "quantity", "quantity", "as_of_date", "date",
                "source_reference", "reference"), java.util.Set.of(), ImportMapping.DateFormat.ISO_8601,
                ImportMapping.QuantityFormat.INTEGER_EA);
        var openingAtLimit = new java.util.HashMap<>(openingRow("1"));
        String openingUnicodeReference = "😀".repeat(100);
        openingAtLimit.put("reference", " " + openingUnicodeReference + " ");
        var acceptedOpening = canonicalizer.canonicalize(ImportDataset.OPENING_STOCK, openingMapping, openingAtLimit);
        assertThat(acceptedOpening.issues()).isEmpty();
        assertThat(acceptedOpening.values().get("source_reference")).isEqualTo(openingUnicodeReference);
        var overLimitOpening = new java.util.HashMap<>(openingRow("1"));
        overLimitOpening.put("reference", "x".repeat(201));
        assertThat(canonicalizer.canonicalize(ImportDataset.OPENING_STOCK, openingMapping, overLimitOpening)
                .issues()).extracting(ImportRowCanonicalizer.Issue::field).contains("source_reference");

        var salesMapping = new ImportMapping(Map.of("store", "store", "sku", "sku", "local_date", "date",
                "sold_quantity", "quantity", "source_reference", "reference"), java.util.Set.of(),
                ImportMapping.DateFormat.ISO_8601, ImportMapping.QuantityFormat.INTEGER_EA);
        var salesAtLimit = Map.of("store", "STORE-A", "sku", "BREAD-1", "date", "2026-11-26",
                "quantity", "1", "reference", "y".repeat(256));
        assertThat(canonicalizer.canonicalize(ImportDataset.DAILY_SALES, salesMapping, salesAtLimit).issues()).isEmpty();
        var salesUnicodeLimit = Map.of("store", "STORE-A", "sku", "BREAD-1", "date", "2026-11-26",
                "quantity", "1", "reference", "😀".repeat(128));
        assertThat(canonicalizer.canonicalize(ImportDataset.DAILY_SALES, salesMapping, salesUnicodeLimit).issues()).isEmpty();
        var overLimitSales = Map.of("store", "STORE-A", "sku", "BREAD-1", "date", "2026-11-26",
                "quantity", "1", "reference", "y".repeat(257));
        assertThat(canonicalizer.canonicalize(ImportDataset.DAILY_SALES, salesMapping, overLimitSales)
                .issues()).extracting(ImportRowCanonicalizer.Issue::field).contains("source_reference");

        var availabilityMapping = new ImportMapping(Map.of("store", "store", "sku", "sku", "local_date", "date",
                "in_stock_flag", "available", "source_reference", "reference"), java.util.Set.of(),
                ImportMapping.DateFormat.ISO_8601, ImportMapping.QuantityFormat.NONE);
        var availabilityAtLimit = Map.of("store", "STORE-A", "sku", "BREAD-1", "date", "2026-11-26",
                "available", "true", "reference", "a".repeat(256));
        assertThat(canonicalizer.canonicalize(ImportDataset.AVAILABILITY, availabilityMapping,
                availabilityAtLimit).issues()).isEmpty();
        var availabilityOverLimit = Map.of("store", "STORE-A", "sku", "BREAD-1", "date", "2026-11-26",
                "available", "true", "reference", "a".repeat(257));
        assertThat(canonicalizer.canonicalize(ImportDataset.AVAILABILITY, availabilityMapping,
                availabilityOverLimit).issues()).extracting(ImportRowCanonicalizer.Issue::field)
                .contains("source_reference");

        var controlCharacter = new java.util.HashMap<>(openingRow("1"));
        controlCharacter.put("reference", "count\u0000physical");
        assertThat(canonicalizer.canonicalize(ImportDataset.OPENING_STOCK, openingMapping, controlCharacter)
                .issues()).extracting(ImportRowCanonicalizer.Issue::field).contains("source_reference");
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
