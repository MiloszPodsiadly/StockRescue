package com.stockrescue.dataimports.persistence;

import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ImportStagingRepository {
    private static final int INSERT_PAGE_SIZE = 500;
    private final JdbcTemplate jdbc;
    private final JdbcClient client;

    public ImportStagingRepository(JdbcTemplate jdbc, JdbcClient client) {
        this.jdbc = jdbc;
        this.client = client;
    }

    public StorageUsage lockOrganizationStorage(UUID organizationId) {
        var usage = client.sql("SELECT raw_bytes,staged_bytes FROM stockrescue.data_import_storage_usage WHERE org_id=:org FOR UPDATE")
                .param("org", organizationId)
                .query((row, index) -> new StorageUsage(row.getLong("raw_bytes"), row.getLong("staged_bytes"))).optional();
        return usage.orElseThrow(() -> new IllegalStateException("Import storage accounting is unavailable"));
    }

    public long measureJsonbBytes(List<StagedRow> rows) {
        if (rows == null || rows.isEmpty() || rows.size() > INSERT_PAGE_SIZE) throw new IllegalArgumentException("Invalid staging page");
        String placeholders = rows.stream().map(ignored -> "(CAST(? AS jsonb))").collect(Collectors.joining(","));
        Object[] parameters = rows.stream().map(StagedRow::rawValuesJson).toArray();
        return jdbc.queryForObject("SELECT coalesce(sum(octet_length(value::text)),0) FROM (VALUES " + placeholders + ") AS page(value)",
                Long.class, parameters);
    }

    public void insertFile(UUID organizationId, UUID runId, UUID fileId, String filename, byte[] bytes, byte[] sha256) {
        client.sql("""
                INSERT INTO stockrescue.data_import_file(id,org_id,run_id,original_filename,media_type,byte_size,raw_sha256,content)
                VALUES (:id,:org,:run,:filename,'text/csv',:size,:hash,:content)
                """)
                .param("id", fileId).param("org", organizationId).param("run", runId).param("filename", filename)
                .param("size", bytes.length).param("hash", sha256, Types.BINARY).param("content", bytes, Types.BINARY).update();
    }

    public void insertRows(UUID organizationId, UUID runId, UUID fileId, List<StagedRow> rows) {
        if (rows == null || rows.isEmpty() || rows.size() > INSERT_PAGE_SIZE) throw new IllegalArgumentException("Invalid staging page");
        String placeholders = rows.stream().map(ignored -> "(?,?,?,1,?,CAST(? AS jsonb),?)").collect(Collectors.joining(","));
        Object[] parameters = new Object[rows.size() * 6];
        int parameter = 0;
        for (var row : rows) {
            parameters[parameter++] = organizationId;
            parameters[parameter++] = runId;
            parameters[parameter++] = fileId;
            parameters[parameter++] = row.recordNumber();
            parameters[parameter++] = row.rawValuesJson();
            parameters[parameter++] = row.rawValuesSha256();
        }
        jdbc.update("""
                INSERT INTO stockrescue.data_import_staging_row(org_id,run_id,file_id,scan_generation,record_number,raw_values,raw_row_sha256)
                VALUES """ + placeholders, parameters);
    }

    public Optional<FileDetail> file(UUID organizationId, UUID runId) {
        return client.sql("""
                SELECT id,original_filename,media_type,byte_size,raw_sha256,content IS NOT NULL AS retained,uploaded_at,purged_at
                FROM stockrescue.data_import_file WHERE org_id=:org AND run_id=:run
                """)
                .param("org", organizationId).param("run", runId)
                .query((row, index) -> new FileDetail(row.getObject("id", UUID.class), row.getString("original_filename"),
                        row.getString("media_type"), row.getInt("byte_size"), row.getBytes("raw_sha256"), row.getBoolean("retained"),
                        row.getTimestamp("uploaded_at").toInstant(), row.getTimestamp("purged_at") == null ? null : row.getTimestamp("purged_at").toInstant()))
                .optional();
    }

    public List<StagedRowView> pageAfter(UUID organizationId, UUID runId, int afterRecordNumber, int limit) {
        return client.sql("""
                SELECT record_number,raw_values::text AS raw_values_json,raw_row_sha256,staged_at
                FROM stockrescue.data_import_staging_row
                WHERE org_id=:org AND run_id=:run AND record_number>:afterRecord
                ORDER BY record_number LIMIT :limit
                """)
                .param("org", organizationId).param("run", runId).param("afterRecord", afterRecordNumber).param("limit", limit)
                .query((row, index) -> new StagedRowView(row.getInt("record_number"), row.getString("raw_values_json"),
                        row.getBytes("raw_row_sha256"), row.getTimestamp("staged_at").toInstant()))
                .list();
    }

    public record StagedRow(int recordNumber, String rawValuesJson, byte[] rawValuesSha256) {
        public StagedRow { rawValuesSha256 = rawValuesSha256.clone(); }
        @Override public byte[] rawValuesSha256() { return rawValuesSha256.clone(); }
    }

    public record StorageUsage(long rawBytes, long stagedBytes) { }

    public record StagedRowView(int recordNumber, String rawValuesJson, byte[] rawValuesSha256, java.time.Instant stagedAt) {
        public StagedRowView { rawValuesSha256 = rawValuesSha256.clone(); }
        @Override public byte[] rawValuesSha256() { return rawValuesSha256.clone(); }
    }

    public record FileDetail(UUID id, String filename, String mediaType, int byteSize, byte[] rawSha256, boolean retained,
            java.time.Instant uploadedAt, java.time.Instant purgedAt) {
        public FileDetail { rawSha256 = rawSha256.clone(); }
        @Override public byte[] rawSha256() { return rawSha256.clone(); }
    }
}
