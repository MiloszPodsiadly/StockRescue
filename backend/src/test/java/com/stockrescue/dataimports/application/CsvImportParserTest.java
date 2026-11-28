package com.stockrescue.dataimports.application;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CsvImportParserTest {
    private final CsvImportParser parser = new CsvImportParser();

    @Test
    void readsBomSemicolonQuotedNewlinesAndKeepsFormulaLikeValuesLiteral() {
        var rows = new ArrayList<java.util.List<String>>();
        var result = parser.parse(bytes("\uFEFFSKU;name;note\r\nA-1;\"Bread; rye\";\"first line\r\nsecond line\"\r\nA-2;=SUM(1,2);\"quoted \"\"value\"\"\"\r\n"),
                ';', (number, line, values) -> rows.add(values));

        assertThat(result.headers()).containsExactly("SKU", "name", "note");
        assertThat(result.recordCount()).isEqualTo(2);
        assertThat(rows).containsExactly(
                java.util.List.of("A-1", "Bread; rye", "first line\r\nsecond line"),
                java.util.List.of("A-2", "=SUM(1,2)", "quoted \"value\""));
    }

    @Test
    void rejectsDuplicateHeadersIgnoringCaseAndUnicodeNormalization() {
        assertThatThrownBy(() -> parser.parse(bytes("sku,SKU\n1,2\n"), ',', (number, line, values) -> { }))
                .isInstanceOf(CsvImportException.class)
                .extracting(failure -> ((CsvImportException) failure).code())
                .isEqualTo(CsvImportException.Code.DUPLICATE_HEADER);
        assertThatThrownBy(() -> parser.parse(bytes("caf\u00e9,cafe\u0301\n1,2\n"), ',', (number, line, values) -> { }))
                .isInstanceOf(CsvImportException.class)
                .extracting(failure -> ((CsvImportException) failure).code())
                .isEqualTo(CsvImportException.Code.DUPLICATE_HEADER);
    }

    @Test
    void rejectsInvalidUtf8MalformedQuotesAndWrongColumnCounts() {
        assertCode(new byte[] {(byte) 0xc3, 0x28}, CsvImportException.Code.INVALID_ENCODING);
        assertCode(bytes("sku,name\n1,\"unfinished\n"), CsvImportException.Code.MALFORMED_CSV);
        assertCode(bytes("sku,name\n1\n"), CsvImportException.Code.INCONSISTENT_COLUMNS);
    }

    @Test
    void preservesEmptyCellsAndRejectsColumnAndRecordOverflow() {
        var rows = new ArrayList<java.util.List<String>>();
        parser.parse(bytes("sku,name\n1,\n"), ',', (number, line, values) -> rows.add(values));
        assertThat(rows).containsExactly(java.util.List.of("1", ""));

        String tooManyColumns = String.join(",", java.util.Collections.nCopies(CsvImportParser.MAX_COLUMNS + 1, "column")) + "\n";
        assertCode(bytes(tooManyColumns), CsvImportException.Code.TOO_MANY_COLUMNS);
        assertCode(bytes("id\n" + "x\n".repeat(CsvImportParser.MAX_RECORDS + 1)), CsvImportException.Code.TOO_MANY_RECORDS);
    }

    @Test
    void enforcesDecodedFieldLimitAndRejectsPostgresNul() {
        assertCode(bytes("sku\n" + "a".repeat(CsvImportParser.MAX_FIELD_CODE_POINTS + 1) + "\n"), CsvImportException.Code.FIELD_TOO_LONG);
        assertCode(bytes("sku\n\u0000\n"), CsvImportException.Code.INVALID_TEXT);
    }

    private void assertCode(byte[] input, CsvImportException.Code code) {
        assertThatThrownBy(() -> parser.parse(input, ',', (number, line, values) -> { }))
                .isInstanceOf(CsvImportException.class)
                .extracting(failure -> ((CsvImportException) failure).code())
                .isEqualTo(code);
    }

    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }
}
