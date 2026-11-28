package com.stockrescue.dataimports.application;

import java.time.LocalDate;
import java.time.Year;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.stockrescue.catalog.domain.DateMarkingType;
import com.stockrescue.catalog.domain.DatePrecision;
import com.stockrescue.catalog.domain.Gtin;
import com.stockrescue.catalog.domain.LotIdentityState;
import com.stockrescue.catalog.domain.ProductCategory;
import com.stockrescue.catalog.domain.Sku;
import com.stockrescue.catalog.domain.UnitOfMeasure;
import com.stockrescue.catalog.application.FoodSafetyProductClassificationConfirmation.ProductProfile;
import com.stockrescue.catalog.application.FoodSafetyProductClassificationConfirmation.SourceType;
import com.stockrescue.dataimports.domain.ImportDataset;
import com.stockrescue.dataimports.domain.ImportMapping;
import com.stockrescue.dataimports.domain.ImportTemplate;
import com.stockrescue.stores.application.OperationalConfiguration.TemperatureClass;

/** Pure, deterministic parsing for the explicitly mapped canonical fields. */
final class ImportRowCanonicalizer {
    private static final DateTimeFormatter ISO_DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT);
    private static final Set<String> COUNTRIES = Set.of(java.util.Locale.getISOCountries());

    Result canonicalize(ImportDataset dataset, ImportMapping mapping, Map<String, String> source) {
        var values = new LinkedHashMap<String, String>();
        var issues = new java.util.ArrayList<Issue>();
        var template = ImportTemplate.valueOf(dataset.name());
        for (var field : template.fields()) {
            var header = mapping.fields().get(field.key());
            if (header == null) continue;
            String raw = source.get(header);
            String value = raw == null ? "" : raw.strip();
            if (value.isEmpty()) {
                if (field.required()) issues.add(error(field.key(), "FIELD_REQUIRED", "A required mapped value is empty."));
                continue;
            }
            if (value.length() > maximumLength(field.key()) || value.codePoints().anyMatch(Character::isISOControl)) {
                issues.add(error(field.key(), "FIELD_INVALID", "The mapped value has an invalid length or contains control characters."));
                continue;
            }
            try {
                values.put(field.key(), normalize(field, value));
            } catch (RuntimeException invalid) {
                issues.add(error(field.key(), issueCode(field.kind()), safeMessage(field.kind())));
            }
        }
        validateDateAndIdentity(dataset, values, issues);
        return new Result(Map.copyOf(values), List.copyOf(issues));
    }

    private static String normalize(ImportTemplate.Field field, String value) {
        return switch (field.kind()) {
            case TEXT, IDENTIFIER -> value;
            case STORE_CODE -> {
                if (!value.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,31}")) throw new IllegalArgumentException();
                yield value.toUpperCase(Locale.ROOT);
            }
            case SKU -> new Sku(value).value();
            case UNIT -> UnitOfMeasure.parse(value).name();
            case GTIN -> new Gtin(value).value();
            case TIME_ZONE -> {
                var zone = ZoneId.of(value);
                if (!value.equals("UTC") && (!value.contains("/") || !ZoneId.getAvailableZoneIds().contains(value)
                        || value.startsWith("posix/") || value.startsWith("right/"))) throw new IllegalArgumentException();
                yield zone.getId();
            }
            case COUNTRY_CODE -> {
                var country = value.toUpperCase(Locale.ROOT);
                if (country.length() != 2 || !COUNTRIES.contains(country)) throw new IllegalArgumentException();
                yield country;
            }
            case DATE -> LocalDate.parse(value, ISO_DATE).format(ISO_DATE);
            case DATE_LABEL -> value;
            case QUANTITY_EA -> {
                if (!value.matches("[0-9]{1,19}")) throw new IllegalArgumentException();
                yield Long.toString(Long.parseLong(value));
            }
            case BOOLEAN -> {
                if (!value.equals("true") && !value.equals("false")) throw new IllegalArgumentException();
                yield value;
            }
            case DATE_MARKING_TYPE -> DateMarkingType.valueOf(value).name();
            case DATE_PRECISION -> DatePrecision.valueOf(value).name();
            case IDENTITY_STATE -> LotIdentityState.valueOf(value).name();
            case PRODUCT_CATEGORY -> ProductCategory.valueOf(value).name();
            case TEMPERATURE_CLASS -> TemperatureClass.valueOf(value).name();
            case STORAGE_CATEGORY -> TemperatureClass.valueOf(value).name();
            case PRODUCT_PROFILE -> ProductProfile.valueOf(value).name();
            case EVIDENCE_SOURCE -> SourceType.valueOf(value).name();
        };
    }

    private static void validateDateAndIdentity(ImportDataset dataset, Map<String, String> values, List<Issue> issues) {
        if (dataset == ImportDataset.LOTS) {
            if (!values.keySet().containsAll(ImportTemplate.valueOf(dataset.name()).requiredFields())) return;
            var type = DateMarkingType.valueOf(values.get("date_marking_type"));
            var precision = DatePrecision.valueOf(values.get("date_precision"));
            var label = values.get("date_label");
            try {
                if (type == DateMarkingType.UNKNOWN || precision == DatePrecision.UNKNOWN) throw new IllegalArgumentException();
                switch (precision) {
                    case DAY -> LocalDate.parse(label, ISO_DATE);
                    case MONTH -> YearMonth.parse(label, DateTimeFormatter.ofPattern("uuuu-MM", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT));
                    case YEAR -> Year.parse(label, DateTimeFormatter.ofPattern("uuuu", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT));
                    case UNKNOWN -> throw new IllegalArgumentException();
                }
                if (type == DateMarkingType.USE_BY && precision != DatePrecision.DAY) throw new IllegalArgumentException();
            } catch (RuntimeException invalid) {
                issues.add(error("date_label", "DATE_MARKING_INVALID", "The date label does not match its explicit type and precision."));
            }
            var identity = LotIdentityState.valueOf(values.get("identity_state"));
            boolean verified = Boolean.parseBoolean(values.get("manufacturer_verified"));
            boolean evidence = present(values.get("manufacturer_identity_key")) && present(values.get("manufacturer_source"))
                    && present(values.get("manufacturer_reference")) && present(values.get("provenance"));
            if (identity == LotIdentityState.CONFIRMED && (!verified || !evidence)
                    || identity == LotIdentityState.CANDIDATE && verified) {
                issues.add(error("identity_state", "LOT_EVIDENCE_INVALID", "Manufacturer identity needs consistent explicit operator evidence."));
            }
            if (!present(values.get("date_source")) || !present(values.get("date_reference"))) {
                issues.add(error("date_reference", "DATE_EVIDENCE_REQUIRED", "The date label needs explicit source evidence."));
            }
        } else if (dataset == ImportDataset.PRODUCTS
                && DateMarkingType.UNKNOWN.name().equals(values.get("date_marking_type"))) {
            issues.add(error("date_marking_type", "DATE_MARKING_TYPE_UNKNOWN", "Choose an explicit supported date-marking type."));
        }
    }

    private static boolean present(String value) { return value != null && !value.isBlank(); }
    private static int maximumLength(String field) {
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
    private static String issueCode(ImportTemplate.Kind kind) {
        return switch (kind) {
            case SKU -> "SKU_INVALID";
            case UNIT, QUANTITY_EA -> "QUANTITY_FORMAT_INVALID";
            case GTIN -> "GTIN_INVALID";
            case TIME_ZONE -> "TIME_ZONE_INVALID";
            case COUNTRY_CODE -> "COUNTRY_CODE_INVALID";
            case DATE, DATE_LABEL -> "DATE_INVALID";
            case BOOLEAN -> "BOOLEAN_INVALID";
            default -> "ENUM_VALUE_INVALID";
        };
    }
    private static String safeMessage(ImportTemplate.Kind kind) {
        return switch (kind) {
            case SKU -> "Use a valid canonical product SKU.";
            case UNIT -> "Only the explicitly supported base unit EA is accepted.";
            case QUANTITY_EA -> "Use a non-negative whole-number quantity within the supported integer range.";
            case GTIN -> "The GTIN format or check digit is invalid.";
            case TIME_ZONE -> "Use an explicit supported IANA time zone.";
            case COUNTRY_CODE -> "Use a valid two-letter country code.";
            case DATE, DATE_LABEL -> "Use the explicitly selected ISO date format and precision.";
            case BOOLEAN -> "Use exactly true or false.";
            default -> "The value is not part of the supported canonical field contract.";
        };
    }
    private static Issue error(String field, String code, String message) { return new Issue(field, code, message, "ERROR"); }

    record Issue(String field, String code, String message, String severity) { }
    record Result(Map<String, String> values, List<Issue> issues) { }
}
