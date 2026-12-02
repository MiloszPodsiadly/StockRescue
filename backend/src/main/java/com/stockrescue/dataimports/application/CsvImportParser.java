package com.stockrescue.dataimports.application;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PushbackReader;
import java.io.Reader;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.springframework.stereotype.Component;

@Component
public final class CsvImportParser {
    public static final int MAX_RECORDS = 100_000;
    public static final int MAX_COLUMNS = 100;
    public static final int MAX_FIELD_CODE_POINTS = 4_096;
    public static final int MAX_HEADER_CODE_POINTS = 128;

    public ScanResult parse(byte[] content, char delimiter, RowConsumer consumer) {
        return parse(content, delimiter, Long.MAX_VALUE, consumer);
    }

    public ScanResult parse(byte[] content, char delimiter, long deadlineNanos, RowConsumer consumer) {
        if (content == null || content.length == 0 || delimiter != ',' && delimiter != ';' || consumer == null) {
            throw new IllegalArgumentException("Invalid CSV import input");
        }
        var format = CSVFormat.DEFAULT.builder()
                .setDelimiter(delimiter)
                .setHeader()
                .setSkipHeaderRecord(true)
                .setIgnoreEmptyLines(false)
                .setAllowMissingColumnNames(false)
                .setLenientEof(false)
                .setTrailingData(false)
                .get();
        try (Reader decoded = new InputStreamReader(new ByteArrayInputStream(content), StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT));
                var reader = withoutLeadingBom(decoded);
                CSVParser parser = CSVParser.parse(reader, format)) {
            List<String> headers = validateHeaders(parser.getHeaderNames());
            int count = 0;
            for (CSVRecord record : parser) {
                if (System.nanoTime() - deadlineNanos >= 0) {
                    throw new CsvImportException(CsvImportException.Code.PROCESSING_TIMEOUT, count, 0);
                }
                int recordNumber = ++count;
                int physicalLine = Math.toIntExact(Math.min(Integer.MAX_VALUE, parser.getCurrentLineNumber()));
                if (recordNumber > MAX_RECORDS) throw new CsvImportException(CsvImportException.Code.TOO_MANY_RECORDS, recordNumber, physicalLine);
                if (record.size() != headers.size()) throw new CsvImportException(CsvImportException.Code.INCONSISTENT_COLUMNS, recordNumber, physicalLine);
                var values = new ArrayList<String>(record.size());
                for (int column = 0; column < record.size(); column++) {
                    String value = record.get(column);
                    int codePoints = value.codePointCount(0, value.length());
                    if (codePoints > MAX_FIELD_CODE_POINTS) throw new CsvImportException(CsvImportException.Code.FIELD_TOO_LONG, recordNumber, physicalLine);
                    if (value.indexOf('\0') >= 0) throw new CsvImportException(CsvImportException.Code.INVALID_TEXT, recordNumber, physicalLine);
                    values.add(value);
                }
                consumer.accept(recordNumber, physicalLine, List.copyOf(values));
            }
            if (count == 0) throw new CsvImportException(CsvImportException.Code.NO_DATA_RECORDS, 0, Math.toIntExact(Math.min(Integer.MAX_VALUE, parser.getCurrentLineNumber())));
            return new ScanResult(headers, count);
        } catch (CsvImportException failure) {
            throw failure;
        } catch (java.nio.charset.CharacterCodingException failure) {
            throw new CsvImportException(CsvImportException.Code.INVALID_ENCODING, 0, 0);
        } catch (IOException | java.io.UncheckedIOException failure) {
            throw new CsvImportException(CsvImportException.Code.MALFORMED_CSV, 0, 0);
        } catch (IllegalArgumentException failure) {
            throw new CsvImportException(CsvImportException.Code.INVALID_HEADER, 0, 0);
        }
    }

    private static PushbackReader withoutLeadingBom(Reader source) throws IOException {
        var reader = new PushbackReader(source, 1);
        int first = reader.read();
        if (first != '\uFEFF' && first >= 0) reader.unread(first);
        return reader;
    }

    private static List<String> validateHeaders(List<String> rawHeaders) {
        if (rawHeaders.isEmpty() || rawHeaders.size() > MAX_COLUMNS) {
            throw new CsvImportException(rawHeaders.isEmpty() ? CsvImportException.Code.INVALID_HEADER
                    : CsvImportException.Code.TOO_MANY_COLUMNS, 0, 1);
        }
        Set<String> normalized = new HashSet<>();
        for (String header : rawHeaders) {
            if (header == null || header.isBlank() || !header.equals(header.strip())
                    || header.codePointCount(0, header.length()) > MAX_HEADER_CODE_POINTS
                    || header.codePoints().anyMatch(Character::isISOControl)) {
                throw new CsvImportException(CsvImportException.Code.INVALID_HEADER, 0, 1);
            }
            String key = Normalizer.normalize(header, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
            if (!normalized.add(key)) throw new CsvImportException(CsvImportException.Code.DUPLICATE_HEADER, 0, 1);
        }
        return List.copyOf(rawHeaders);
    }

    @FunctionalInterface
    public interface RowConsumer {
        void accept(int recordNumber, int physicalLine, List<String> values) throws IOException;
    }

    public record ScanResult(List<String> headers, int recordCount) {
        public ScanResult { headers = List.copyOf(headers); }
    }
}
