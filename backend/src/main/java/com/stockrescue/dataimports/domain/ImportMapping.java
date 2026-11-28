package com.stockrescue.dataimports.domain;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Immutable mapping from canonical field keys to exact uploaded headers. */
public record ImportMapping(Map<String, String> fields, Set<String> ignoredColumns,
        DateFormat dateFormat, QuantityFormat quantityFormat) {
    public enum DateFormat { NONE, ISO_8601 }
    public enum QuantityFormat { NONE, INTEGER_EA }

    public ImportMapping {
        if (fields == null || ignoredColumns == null || dateFormat == null || quantityFormat == null
                || fields.size() > 100 || ignoredColumns.size() > 100) invalid();
        fields = Map.copyOf(fields);
        ignoredColumns = Set.copyOf(ignoredColumns);
        if (fields.entrySet().stream().anyMatch(entry -> blank(entry.getKey()) || blank(entry.getValue()))
                || ignoredColumns.stream().anyMatch(ImportMapping::blank)) invalid();
    }

    public void validate(ImportDataset dataset, java.util.List<String> headers) {
        if (dataset == null || headers == null || headers.isEmpty() || headers.size() > 100
                || headers.stream().distinct().count() != headers.size()) invalid();
        var template = ImportTemplate.valueOf(dataset.name());
        var usedHeaders = new HashSet<String>();
        for (var entry : fields.entrySet()) {
            var descriptor = template.field(entry.getKey());
            if (descriptor == null || !headers.contains(entry.getValue()) || !usedHeaders.add(entry.getValue())) invalid();
        }
        if (!fields.keySet().containsAll(template.requiredFields())) invalid();
        for (String header : headers) {
            if (!usedHeaders.contains(header) && !ignoredColumns.contains(header)) invalid();
        }
        if (ignoredColumns.stream().anyMatch(header -> !headers.contains(header) || usedHeaders.contains(header))) invalid();

        boolean hasDate = template.fields().stream().anyMatch(field -> fields.containsKey(field.key())
                && (field.kind() == ImportTemplate.Kind.DATE || field.kind() == ImportTemplate.Kind.DATE_LABEL));
        boolean hasQuantity = template.fields().stream().anyMatch(field -> fields.containsKey(field.key())
                && field.kind() == ImportTemplate.Kind.QUANTITY_EA);
        if (dateFormat != (hasDate ? DateFormat.ISO_8601 : DateFormat.NONE)
                || quantityFormat != (hasQuantity ? QuantityFormat.INTEGER_EA : QuantityFormat.NONE)) invalid();
    }

    private static boolean blank(String value) { return value == null || value.isBlank() || value.codePoints().anyMatch(Character::isISOControl); }
    private static void invalid() { throw new IllegalArgumentException("Invalid import mapping"); }
}
