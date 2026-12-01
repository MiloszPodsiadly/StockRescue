package com.stockrescue.dataimports.persistence;

import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ImportRetentionRepository {
    private static final int MAX_RUN_BATCH = 100;
    private static final int MAX_FILE_BATCH = 1_000;
    private static final int MAX_STAGING_BATCH = 5_000;
    private static final int MAX_PREVIEW_PAYLOAD_BATCH = 5_000;

    private final JdbcClient jdbc;

    public ImportRetentionRepository(JdbcClient jdbc) { this.jdbc = jdbc; }

    public List<InactiveRun> lockInactiveRuns(Instant inactiveBefore, int requestedLimit) {
        int limit = Math.clamp(requestedLimit, 1, MAX_RUN_BATCH);
        return jdbc.sql("""
                SELECT org_id,id,status,retry_status,version
                FROM stockrescue.data_import_run
                WHERE updated_at<=:inactiveBefore
                  AND status IN ('UPLOADED','SCANNED','MAPPED','VALIDATING','VALIDATED',
                      'VALIDATED_WITH_WARNINGS','PREVIEWED','READY_TO_COMMIT','FAILED_RECOVERABLE')
                  AND NOT (status='FAILED_RECOVERABLE' AND retry_status='COMMITTING')
                ORDER BY updated_at,org_id,id
                LIMIT :limit FOR UPDATE SKIP LOCKED
                """)
                .param("inactiveBefore", utc(inactiveBefore), Types.TIMESTAMP_WITH_TIMEZONE).param("limit", limit)
                .query((row, index) -> new InactiveRun(row.getObject("org_id", UUID.class),
                        row.getObject("id", UUID.class), row.getString("status"),
                        row.getString("retry_status"), row.getLong("version")))
                .list();
    }

    public int expireInactiveRun(InactiveRun run, Instant inactiveBefore) {
        return jdbc.sql("""
                UPDATE stockrescue.data_import_run
                SET status='ABORTED',retry_status=NULL,failure_code='IMPORT_RUN_EXPIRED',version=version+1
                WHERE org_id=:org AND id=:id AND version=:version AND status=:status
                  AND updated_at<=:inactiveBefore
                  AND NOT (status='FAILED_RECOVERABLE' AND retry_status='COMMITTING')
                """)
                .param("org", run.organizationId()).param("id", run.id()).param("version", run.version())
                .param("status", run.status())
                .param("inactiveBefore", utc(inactiveBefore), Types.TIMESTAMP_WITH_TIMEZONE).update();
    }

    public int purgeExpiredFiles(Instant terminalBefore, Instant purgedAt, int requestedLimit) {
        int limit = Math.clamp(requestedLimit, 1, MAX_FILE_BATCH);
        return jdbc.sql("""
                WITH expired AS (
                    SELECT f.org_id,f.run_id,f.id FROM stockrescue.data_import_file f
                    JOIN stockrescue.data_import_run r ON r.org_id=f.org_id AND r.id=f.run_id
                    WHERE f.content IS NOT NULL AND f.uploaded_at<=:terminalBefore AND r.updated_at<=:terminalBefore
                      AND (r.status IN ('RECONCILED','DUPLICATE','REJECTED','FAILED_TERMINAL','ABORTED')
                        OR (r.status='COMMITTED' AND r.dataset_type<>'OPENING_STOCK'))
                    ORDER BY f.uploaded_at,f.org_id,f.run_id,f.id
                    LIMIT :limit FOR UPDATE OF f SKIP LOCKED
                )
                UPDATE stockrescue.data_import_file f SET content=NULL,purged_at=:purgedAt
                FROM expired e WHERE f.org_id=e.org_id AND f.run_id=e.run_id AND f.id=e.id
                """)
                .param("terminalBefore", utc(terminalBefore), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("purgedAt", utc(purgedAt), Types.TIMESTAMP_WITH_TIMEZONE).param("limit", limit).update();
    }

    public int purgeExpiredStaging(Instant terminalBefore, Instant purgedAt, int requestedLimit) {
        int limit = Math.clamp(requestedLimit, 1, MAX_STAGING_BATCH);
        return jdbc.sql("""
                WITH expired AS (
                    SELECT s.org_id,s.run_id,s.file_id,s.scan_generation,s.record_number
                    FROM stockrescue.data_import_staging_row s
                    JOIN stockrescue.data_import_run r ON r.org_id=s.org_id AND r.id=s.run_id
                    WHERE s.raw_values IS NOT NULL AND s.staged_at<=:terminalBefore AND r.updated_at<=:terminalBefore
                      AND (r.status IN ('RECONCILED','DUPLICATE','REJECTED','FAILED_TERMINAL','ABORTED')
                        OR (r.status='COMMITTED' AND r.dataset_type<>'OPENING_STOCK'))
                    ORDER BY s.staged_at,s.org_id,s.run_id,s.record_number
                    LIMIT :limit FOR UPDATE OF s SKIP LOCKED
                )
                UPDATE stockrescue.data_import_staging_row s SET raw_values=NULL,purged_at=:purgedAt
                FROM expired e WHERE s.org_id=e.org_id AND s.run_id=e.run_id AND s.file_id=e.file_id
                  AND s.scan_generation=e.scan_generation AND s.record_number=e.record_number
                """)
                .param("terminalBefore", utc(terminalBefore), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("purgedAt", utc(purgedAt), Types.TIMESTAMP_WITH_TIMEZONE).param("limit", limit).update();
    }

    public List<PreviewPayloadCandidate> lockExpiredPreviewPayload(Instant terminalBefore, int requestedLimit) {
        int limit = Math.clamp(requestedLimit, 1, MAX_PREVIEW_PAYLOAD_BATCH);
        return jdbc.sql("""
                WITH eligible_runs AS MATERIALIZED (
                    SELECT r.org_id,r.id,r.updated_at
                    FROM stockrescue.data_import_run r
                    WHERE r.updated_at<=:terminalBefore
                      AND (r.status IN ('RECONCILED','DUPLICATE','REJECTED','FAILED_TERMINAL','ABORTED')
                        OR (r.status='COMMITTED' AND r.dataset_type<>'OPENING_STOCK'))
                      AND EXISTS (
                        SELECT 1 FROM stockrescue.data_import_preview_row p
                        JOIN stockrescue.data_import_preview_manifest m ON m.org_id=p.org_id AND m.run_id=p.run_id
                          AND m.id=p.preview_id AND m.preview_digest=p.preview_digest
                        WHERE p.org_id=r.org_id AND p.run_id=r.id AND p.resolution IS NOT NULL
                          AND greatest(m.created_at,r.updated_at)<=:terminalBefore)
                    ORDER BY r.updated_at,r.org_id,r.id
                    LIMIT 100 FOR UPDATE OF r SKIP LOCKED
                ), eligible AS MATERIALIZED (
                    SELECT p.org_id,p.run_id,p.preview_id,p.record_number,
                        octet_length(p.resolution::text)::bigint AS payload_bytes
                    FROM eligible_runs r
                    JOIN stockrescue.data_import_preview_row p ON p.org_id=r.org_id AND p.run_id=r.id
                    JOIN stockrescue.data_import_preview_manifest m ON m.org_id=p.org_id AND m.run_id=p.run_id
                      AND m.id=p.preview_id AND m.preview_digest=p.preview_digest
                    WHERE p.resolution IS NOT NULL AND greatest(m.created_at,r.updated_at)<=:terminalBefore
                    ORDER BY greatest(m.created_at,r.updated_at),p.org_id,p.run_id,p.preview_id,p.record_number
                    LIMIT :limit FOR UPDATE OF p SKIP LOCKED
                )
                SELECT org_id,run_id,preview_id,record_number,payload_bytes
                FROM eligible ORDER BY org_id,run_id,preview_id,record_number
                """)
                .param("terminalBefore", utc(terminalBefore), Types.TIMESTAMP_WITH_TIMEZONE).param("limit", limit)
                .query((row, index) -> new PreviewPayloadCandidate(row.getObject("org_id", UUID.class),
                        row.getObject("run_id", UUID.class), row.getObject("preview_id", UUID.class),
                        row.getInt("record_number"), row.getLong("payload_bytes"))).list();
    }

    public List<PreviewPayloadCandidate> purgeExpiredPreviewPayload(List<PreviewPayloadCandidate> candidates,
            Instant terminalBefore) {
        if (candidates.isEmpty()) return List.of();
        if (candidates.size() > MAX_PREVIEW_PAYLOAD_BATCH) {
            throw new IllegalArgumentException("Preview retention candidate batch exceeds its bound");
        }
        Set<PreviewPayloadKey> uniqueKeys = new HashSet<>();
        StringBuilder values = new StringBuilder();
        for (int index = 0; index < candidates.size(); index++) {
            PreviewPayloadCandidate candidate = candidates.get(index);
            if (!uniqueKeys.add(candidate.key())) {
                throw new IllegalArgumentException("Preview retention candidate keys must be unique");
            }
            if (index > 0) values.append(',');
            values.append("(:org").append(index).append(",:run").append(index)
                    .append(",:preview").append(index).append(",:record").append(index)
                    .append(",:payloadBytes").append(index).append(')');
        }
        String sql = """
                WITH selected(org_id,run_id,preview_id,record_number,payload_bytes) AS MATERIALIZED (
                    VALUES %s
                ), purged AS (
                    UPDATE stockrescue.data_import_preview_row p SET resolution=NULL
                    FROM selected s
                    JOIN stockrescue.data_import_run r ON r.org_id=s.org_id AND r.id=s.run_id
                    JOIN stockrescue.data_import_preview_manifest m ON m.org_id=s.org_id AND m.run_id=s.run_id
                      AND m.id=s.preview_id
                    WHERE p.org_id=s.org_id AND p.run_id=s.run_id AND p.preview_id=s.preview_id
                      AND p.record_number=s.record_number AND p.resolution IS NOT NULL
                      AND p.preview_digest=m.preview_digest
                      AND r.updated_at<=:terminalBefore AND greatest(m.created_at,r.updated_at)<=:terminalBefore
                      AND (r.status IN ('RECONCILED','DUPLICATE','REJECTED','FAILED_TERMINAL','ABORTED')
                        OR (r.status='COMMITTED' AND r.dataset_type<>'OPENING_STOCK'))
                    RETURNING p.org_id,p.run_id,p.preview_id,p.record_number,s.payload_bytes
                )
                SELECT org_id,run_id,preview_id,record_number,payload_bytes
                FROM purged ORDER BY org_id,run_id,preview_id,record_number
                """.formatted(values);
        var statement = jdbc.sql(sql).param("terminalBefore", utc(terminalBefore), Types.TIMESTAMP_WITH_TIMEZONE);
        for (int index = 0; index < candidates.size(); index++) {
            PreviewPayloadCandidate candidate = candidates.get(index);
            statement = statement.param("org" + index, candidate.organizationId())
                    .param("run" + index, candidate.runId()).param("preview" + index, candidate.previewId())
                    .param("record" + index, candidate.recordNumber()).param("payloadBytes" + index,
                            candidate.payloadBytes());
        }
        return statement.query((row, index) -> new PreviewPayloadCandidate(row.getObject("org_id", UUID.class),
                row.getObject("run_id", UUID.class), row.getObject("preview_id", UUID.class),
                row.getInt("record_number"), row.getLong("payload_bytes"))).list();
    }

    public Backlog backlog(Instant inactiveBefore, int inactiveDays, Instant fileBefore, Instant stagingBefore) {
        long rows = jdbc.sql("""
                SELECT
                    (SELECT count(*) FROM stockrescue.data_import_run
                     WHERE updated_at<=:inactiveBefore
                       AND status IN ('UPLOADED','SCANNED','MAPPED','VALIDATING','VALIDATED',
                           'VALIDATED_WITH_WARNINGS','PREVIEWED','READY_TO_COMMIT','FAILED_RECOVERABLE')
                       AND NOT (status='FAILED_RECOVERABLE' AND retry_status='COMMITTING'))
                    + (SELECT count(*) FROM stockrescue.data_import_file f
                       JOIN stockrescue.data_import_run r ON r.org_id=f.org_id AND r.id=f.run_id
                       WHERE f.content IS NOT NULL AND f.uploaded_at<=:fileBefore AND r.updated_at<=:fileBefore
                         AND (r.status IN ('RECONCILED','DUPLICATE','REJECTED','FAILED_TERMINAL','ABORTED')
                           OR (r.status='COMMITTED' AND r.dataset_type<>'OPENING_STOCK')))
                    + (SELECT count(*) FROM stockrescue.data_import_staging_row s
                       JOIN stockrescue.data_import_run r ON r.org_id=s.org_id AND r.id=s.run_id
                       WHERE s.raw_values IS NOT NULL AND s.staged_at<=:stagingBefore AND r.updated_at<=:stagingBefore
                         AND (r.status IN ('RECONCILED','DUPLICATE','REJECTED','FAILED_TERMINAL','ABORTED')
                           OR (r.status='COMMITTED' AND r.dataset_type<>'OPENING_STOCK')))
                    + (SELECT count(*) FROM stockrescue.data_import_preview_row p
                       JOIN stockrescue.data_import_preview_manifest m ON m.org_id=p.org_id AND m.run_id=p.run_id
                         AND m.id=p.preview_id AND m.preview_digest=p.preview_digest
                       JOIN stockrescue.data_import_run r ON r.org_id=p.org_id AND r.id=p.run_id
                       WHERE p.resolution IS NOT NULL AND greatest(m.created_at,r.updated_at)<=:stagingBefore
                         AND (r.status IN ('RECONCILED','DUPLICATE','REJECTED','FAILED_TERMINAL','ABORTED')
                           OR (r.status='COMMITTED' AND r.dataset_type<>'OPENING_STOCK')))
                """)
                .param("inactiveBefore", utc(inactiveBefore), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("fileBefore", utc(fileBefore), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("stagingBefore", utc(stagingBefore), Types.TIMESTAMP_WITH_TIMEZONE).query(Long.class).single();
        long oldestAge = jdbc.sql("""
                SELECT coalesce(greatest(0,floor(extract(epoch FROM clock_timestamp()-min(eligible_at))))::bigint,0)
                FROM (
                    SELECT updated_at+(:inactiveDays * INTERVAL '1 day') AS eligible_at
                    FROM stockrescue.data_import_run
                    WHERE updated_at<=:inactiveBefore
                      AND status IN ('UPLOADED','SCANNED','MAPPED','VALIDATING','VALIDATED',
                          'VALIDATED_WITH_WARNINGS','PREVIEWED','READY_TO_COMMIT','FAILED_RECOVERABLE')
                      AND NOT (status='FAILED_RECOVERABLE' AND retry_status='COMMITTING')
                    UNION ALL
                    SELECT greatest(f.uploaded_at,r.updated_at)+INTERVAL '90 days'
                    FROM stockrescue.data_import_file f
                    JOIN stockrescue.data_import_run r ON r.org_id=f.org_id AND r.id=f.run_id
                    WHERE f.content IS NOT NULL AND greatest(f.uploaded_at,r.updated_at)<=:fileBefore
                      AND (r.status IN ('RECONCILED','DUPLICATE','REJECTED','FAILED_TERMINAL','ABORTED')
                        OR (r.status='COMMITTED' AND r.dataset_type<>'OPENING_STOCK'))
                    UNION ALL
                    SELECT greatest(s.staged_at,r.updated_at)+INTERVAL '365 days'
                    FROM stockrescue.data_import_staging_row s
                    JOIN stockrescue.data_import_run r ON r.org_id=s.org_id AND r.id=s.run_id
                    WHERE s.raw_values IS NOT NULL AND greatest(s.staged_at,r.updated_at)<=:stagingBefore
                      AND (r.status IN ('RECONCILED','DUPLICATE','REJECTED','FAILED_TERMINAL','ABORTED')
                        OR (r.status='COMMITTED' AND r.dataset_type<>'OPENING_STOCK'))
                    UNION ALL
                    SELECT greatest(m.created_at,r.updated_at)+INTERVAL '365 days'
                    FROM stockrescue.data_import_preview_row p
                    JOIN stockrescue.data_import_preview_manifest m ON m.org_id=p.org_id AND m.run_id=p.run_id
                      AND m.id=p.preview_id AND m.preview_digest=p.preview_digest
                    JOIN stockrescue.data_import_run r ON r.org_id=p.org_id AND r.id=p.run_id
                    WHERE p.resolution IS NOT NULL AND greatest(m.created_at,r.updated_at)<=:stagingBefore
                      AND (r.status IN ('RECONCILED','DUPLICATE','REJECTED','FAILED_TERMINAL','ABORTED')
                        OR (r.status='COMMITTED' AND r.dataset_type<>'OPENING_STOCK'))
                ) eligible
                """)
                .param("inactiveBefore", utc(inactiveBefore), Types.TIMESTAMP_WITH_TIMEZONE).param("inactiveDays", inactiveDays)
                .param("fileBefore", utc(fileBefore), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("stagingBefore", utc(stagingBefore), Types.TIMESTAMP_WITH_TIMEZONE).query(Long.class).single();
        var storage = jdbc.sql("SELECT coalesce(sum(preview_bytes),0)::bigint AS preview_bytes, "
                        + "coalesce(sum(evidence_bytes),0)::bigint AS evidence_bytes FROM stockrescue.data_import_storage_usage")
                .query((row, index) -> new long[] {row.getLong("preview_bytes"), row.getLong("evidence_bytes")}).single();
        return new Backlog(rows, oldestAge, storage[0], storage[1]);
    }

    private static OffsetDateTime utc(Instant value) { return value.atOffset(ZoneOffset.UTC); }

    public record InactiveRun(UUID organizationId, UUID id, String status, String retryStatus, long version) { }
    public record PreviewPayloadKey(UUID organizationId, UUID runId, UUID previewId, int recordNumber) { }
    public record PreviewPayloadCandidate(UUID organizationId, UUID runId, UUID previewId, int recordNumber,
            long payloadBytes) {
        public PreviewPayloadKey key() { return new PreviewPayloadKey(organizationId, runId, previewId, recordNumber); }
    }
    public record BatchResult(int expiredRuns, int purgedFiles, int purgedStagingRows, int purgedPreviewRows) {
        public int totalChanges() { return expiredRuns + purgedFiles + purgedStagingRows + purgedPreviewRows; }
    }
    public record Backlog(long eligibleRows, long oldestEligibleAgeSeconds, long previewPayloadBytes,
            long durableEvidenceBytes) { }
}
