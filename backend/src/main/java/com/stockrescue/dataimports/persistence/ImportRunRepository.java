package com.stockrescue.dataimports.persistence;

import java.sql.Types;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.stockrescue.access.application.EffectivePermissions.StoreAction;
import com.stockrescue.access.application.EffectivePermissions.StorePermission;
import com.stockrescue.dataimports.domain.ImportDataset;
import com.stockrescue.dataimports.domain.ImportRun;
import com.stockrescue.dataimports.domain.ImportRunConflict;
import com.stockrescue.dataimports.domain.ImportRunStatus;
import tools.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Tenant-qualified persistence for the import lifecycle; command authorization and audit stay in the application layer. */
@Repository
public class ImportRunRepository {
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public ImportRunRepository(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public void create(ImportRun run, UUID actorId, UUID membershipId, UUID auditEntryId) {
        create(run, actorId, membershipId, auditEntryId, UUID.randomUUID(), new byte[32]);
    }

    public void create(ImportRun run, UUID actorId, UUID membershipId, UUID auditEntryId,
            UUID requestId, byte[] requestDigest) {
        if (requestId == null || requestDigest == null || requestDigest.length != 32) {
            throw new IllegalArgumentException("Invalid import request identity");
        }
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_run(id,org_id,source_id,store_id,dataset_type,status,retry_status,
                    mapping_revision,validation_revision,preview_digest,reconciliation_run_id,created_by_membership_id,
                    created_by_user_id,audit_entry_id,request_id,request_digest,version)
                VALUES (:id,:org,:source,:store,:dataset,:status,:retry,:mapping,:validation,:preview,:reconciliation,
                    :membership,:actor,:audit,:request,:requestDigest,:version)
                """)
                .param("id", run.id()).param("org", run.organizationId()).param("source", run.sourceId())
                .param("store", run.storeId(), Types.OTHER).param("dataset", run.dataset().name())
                .param("status", run.status().name()).param("retry", run.retryStatus() == null ? null : run.retryStatus().name(), Types.VARCHAR)
                .param("mapping", run.mappingRevision()).param("validation", run.validationRevision())
                .param("preview", run.previewDigest(), Types.BINARY).param("reconciliation", run.reconciliationRunId(), Types.OTHER)
                .param("membership", membershipId).param("actor", actorId).param("audit", auditEntryId)
                .param("request", requestId).param("requestDigest", requestDigest, Types.BINARY)
                .param("version", run.version()).update();
    }

    public Optional<UploadReplay> uploadReplay(UUID organizationId, UUID actorId, UUID requestId) {
        return jdbc.sql("""
                SELECT id,request_digest FROM stockrescue.data_import_run
                WHERE org_id=:org AND created_by_user_id=:actor AND request_id=:request
                """)
                .param("org", organizationId).param("actor", actorId).param("request", requestId)
                .query((row, index) -> new UploadReplay(row.getObject("id", UUID.class), row.getBytes("request_digest")))
                .optional();
    }

    public long pendingActivationCount() {
        return jdbc.sql("""
                SELECT count(*) FROM stockrescue.data_import_run
                WHERE status IN ('READY_TO_COMMIT','COMMITTING')
                    OR (status='FAILED_RECOVERABLE' AND retry_status IN ('READY_TO_COMMIT','COMMITTING'))
                """).query(Long.class).single();
    }

    public Optional<RunDetail> detail(UUID organizationId, UUID runId) {
        return jdbc.sql("""
                SELECT id,source_id,store_id,dataset_type,status,retry_status,mapping_revision,validation_revision,
                    preview_digest,reconciliation_run_id,duplicate_of_run_id,duplicate_semantic_sha256,
                    source_record_count,headers::text AS headers_json,
                    delimiter,version,warning_count,blocking_count,created_at,updated_at,failure_code,
                    EXISTS (SELECT 1 FROM stockrescue.data_import_preview_confirmation c
                        WHERE c.org_id=data_import_run.org_id AND c.run_id=data_import_run.id
                            AND c.preview_digest=data_import_run.preview_digest) AS preview_confirmed,
                    EXISTS (SELECT 1 FROM stockrescue.audit_entry v
                        WHERE v.org_id=data_import_run.org_id AND v.resource_type='data-import-run'
                            AND v.resource_id=data_import_run.id AND v.action='IMPORT_VALIDATION_COMPLETED'
                            AND v.changes->>'validationRevision'=data_import_run.validation_revision::text
                            AND v.changes->>'mappingRevision'=data_import_run.mapping_revision::text)
                        AS validation_completed_for_current_mapping
                FROM stockrescue.data_import_run WHERE org_id=:org AND id=:id
                """)
                .param("org", organizationId).param("id", runId)
                .query((row, index) -> new RunDetail(row.getObject("id", UUID.class), row.getObject("source_id", UUID.class),
                        row.getObject("store_id", UUID.class), ImportDataset.valueOf(row.getString("dataset_type")),
                        ImportRunStatus.valueOf(row.getString("status")),
                        row.getString("retry_status") == null ? null : ImportRunStatus.valueOf(row.getString("retry_status")),
                        row.getInt("mapping_revision"), row.getInt("validation_revision"), row.getBytes("preview_digest"),
                        row.getObject("reconciliation_run_id", UUID.class), row.getObject("duplicate_of_run_id", UUID.class),
                        row.getBytes("duplicate_semantic_sha256"),
                        row.getInt("source_record_count"), row.getString("headers_json"),
                        row.getString("delimiter"), row.getLong("version"), row.getInt("warning_count"), row.getInt("blocking_count"),
                        row.getTimestamp("created_at").toInstant(),
                        row.getTimestamp("updated_at").toInstant(), row.getString("failure_code"), row.getBoolean("preview_confirmed"),
                        row.getBoolean("validation_completed_for_current_mapping")))
                .optional();
    }

    public List<RunSummary> page(UUID organizationId, ImportDataset dataset, ImportRunStatus status,
            UUID sourceId, UUID storeId, int offset, int limit, boolean manageOrganizationImports,
            List<StorePermission> storeGrants) {
        if (manageOrganizationImports) {
            return jdbc.sql("""
                    SELECT r.id,r.source_id,r.store_id,r.dataset_type,r.status,r.version,r.warning_count,r.blocking_count,
                        r.source_record_count,r.created_at,r.updated_at,f.original_filename AS filename,s.name AS store_name,src.display_name AS source_name
                    FROM stockrescue.data_import_run r
                    JOIN stockrescue.data_import_file f ON f.org_id=r.org_id AND f.run_id=r.id
                    JOIN stockrescue.data_import_source src ON src.org_id=r.org_id AND src.id=r.source_id
                    LEFT JOIN stockrescue.store s ON s.org_id=r.org_id AND s.id=r.store_id
                    WHERE r.org_id=:org AND (r.store_id IS NULL OR s.active=true)
                        AND (:dataset IS NULL OR r.dataset_type=:dataset)
                        AND (:status IS NULL OR r.status=:status)
                        AND (CAST(:sourceId AS uuid) IS NULL OR r.source_id=:sourceId)
                        AND (CAST(:storeId AS uuid) IS NULL OR r.store_id=:storeId)
                    ORDER BY r.created_at DESC,r.id DESC LIMIT :limit OFFSET :offset
                    """)
                    .param("org", organizationId).param("dataset", dataset == null ? null : dataset.name(), Types.VARCHAR)
                    .param("status", status == null ? null : status.name(), Types.VARCHAR)
                    .param("sourceId", sourceId, Types.OTHER).param("storeId", storeId, Types.OTHER)
                    .param("limit", limit + 1).param("offset", offset)
                    .query(ImportRunRepository::runSummary).list();
        }
        var readableStores = storeGrants.stream().filter(grant -> grant.actions().contains(StoreAction.READ_STORE))
                .map(StorePermission::storeId).distinct().toList();
        if (readableStores.isEmpty() || dataset == ImportDataset.STORES || dataset == ImportDataset.PRODUCTS
                || storeId != null && !readableStores.contains(storeId)) return List.of();
        return jdbc.sql("""
                SELECT r.id,r.source_id,r.store_id,r.dataset_type,r.status,r.version,r.warning_count,r.blocking_count,
                    r.source_record_count,r.created_at,r.updated_at,f.original_filename AS filename,s.name AS store_name,src.display_name AS source_name
                FROM stockrescue.data_import_run r
                JOIN stockrescue.data_import_file f ON f.org_id=r.org_id AND f.run_id=r.id
                JOIN stockrescue.data_import_source src ON src.org_id=r.org_id AND src.id=r.source_id
                JOIN stockrescue.store s ON s.org_id=r.org_id AND s.id=r.store_id AND s.active=true
                WHERE r.org_id=:org AND r.store_id IN (:readableStores)
                    AND (:dataset IS NULL OR r.dataset_type=:dataset)
                    AND (:status IS NULL OR r.status=:status)
                    AND (CAST(:sourceId AS uuid) IS NULL OR r.source_id=:sourceId)
                    AND (CAST(:storeId AS uuid) IS NULL OR r.store_id=:storeId)
                ORDER BY r.created_at DESC,r.id DESC LIMIT :limit OFFSET :offset
                """)
                .param("org", organizationId).param("readableStores", readableStores)
                .param("dataset", dataset == null ? null : dataset.name(), Types.VARCHAR)
                .param("status", status == null ? null : status.name(), Types.VARCHAR)
                .param("sourceId", sourceId, Types.OTHER).param("storeId", storeId, Types.OTHER)
                .param("limit", limit + 1).param("offset", offset)
                .query(ImportRunRepository::runSummary).list();
    }

    private static RunSummary runSummary(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new RunSummary(row.getObject("id", UUID.class), row.getObject("source_id", UUID.class),
                row.getObject("store_id", UUID.class), ImportDataset.valueOf(row.getString("dataset_type")),
                ImportRunStatus.valueOf(row.getString("status")), row.getLong("version"), row.getInt("warning_count"),
                row.getInt("blocking_count"), row.getInt("source_record_count"),
                row.getTimestamp("created_at").toInstant(), row.getTimestamp("updated_at").toInstant(),
                row.getString("filename"), row.getString("source_name"), row.getString("store_name"));
    }

    public void lockUploadRequest(UUID organizationId, UUID actorId, UUID requestId) {
        String key = organizationId + ":" + actorId + ":" + requestId;
        jdbc.sql("SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtextextended(:key,0))) AS locked")
                .param("key", key).query(Long.class).single();
    }

    public void completeScan(ImportRun next, long expectedVersion, List<String> headers, char delimiter, int recordCount) {
        if (next.status() != ImportRunStatus.SCANNED || expectedVersion < 0 || next.version() != expectedVersion + 1
                || headers == null || headers.isEmpty() || headers.size() > 100 || recordCount < 1 || recordCount > 100000
                || delimiter != ',' && delimiter != ';') throw new IllegalArgumentException("Invalid structural scan result");
        int changed = jdbc.sql("""
                UPDATE stockrescue.data_import_run SET status=:status,retry_status=NULL,source_record_count=:recordCount,
                    headers=CAST(:headers AS jsonb),delimiter=:delimiter,version=:nextVersion
                WHERE org_id=:org AND id=:id AND version=:expectedVersion AND status='UPLOADED'
                """)
                .param("status", next.status().name()).param("recordCount", recordCount)
                .param("headers", json.writeValueAsString(headers))
                .param("delimiter", String.valueOf(delimiter)).param("nextVersion", next.version())
                .param("org", next.organizationId()).param("id", next.id()).param("expectedVersion", expectedVersion).update();
        if (changed != 1) throw new ImportRunConflict();
    }

    public Optional<ImportRun> find(UUID organizationId, UUID runId) {
        return jdbc.sql("""
                SELECT org_id,id,source_id,store_id,dataset_type,status,retry_status,mapping_revision,
                    validation_revision,preview_digest,reconciliation_run_id,duplicate_of_run_id,
                    duplicate_semantic_sha256,version
                FROM stockrescue.data_import_run WHERE org_id=:org AND id=:id
                """)
                .param("org", organizationId).param("id", runId)
                .query((row, index) -> new ImportRun(row.getObject("org_id", UUID.class), row.getObject("id", UUID.class),
                        row.getObject("source_id", UUID.class), row.getObject("store_id", UUID.class),
                        ImportDataset.valueOf(row.getString("dataset_type")), ImportRunStatus.valueOf(row.getString("status")),
                        row.getString("retry_status") == null ? null : ImportRunStatus.valueOf(row.getString("retry_status")),
                        row.getInt("mapping_revision"), row.getInt("validation_revision"), row.getBytes("preview_digest"),
                        row.getObject("reconciliation_run_id", UUID.class), row.getObject("duplicate_of_run_id", UUID.class),
                        row.getBytes("duplicate_semantic_sha256"),
                        row.getLong("version")))
                .optional();
    }

    public Optional<ImportRun> findForUpdate(UUID organizationId, UUID runId) {
        return jdbc.sql("""
                SELECT org_id,id,source_id,store_id,dataset_type,status,retry_status,mapping_revision,
                    validation_revision,preview_digest,reconciliation_run_id,duplicate_of_run_id,
                    duplicate_semantic_sha256,version
                FROM stockrescue.data_import_run WHERE org_id=:org AND id=:id FOR UPDATE
                """)
                .param("org", organizationId).param("id", runId)
                .query((row, index) -> new ImportRun(row.getObject("org_id", UUID.class), row.getObject("id", UUID.class),
                        row.getObject("source_id", UUID.class), row.getObject("store_id", UUID.class),
                        ImportDataset.valueOf(row.getString("dataset_type")), ImportRunStatus.valueOf(row.getString("status")),
                        row.getString("retry_status") == null ? null : ImportRunStatus.valueOf(row.getString("retry_status")),
                        row.getInt("mapping_revision"), row.getInt("validation_revision"), row.getBytes("preview_digest"),
                        row.getObject("reconciliation_run_id", UUID.class), row.getObject("duplicate_of_run_id", UUID.class),
                        row.getBytes("duplicate_semantic_sha256"),
                        row.getLong("version")))
                .optional();
    }

    public void transition(ImportRun next, long expectedVersion) {
        transition(next, expectedVersion, null, null);
    }

    public void transition(ImportRun next, long expectedVersion, Integer warningCount, Integer blockingCount) {
        if (expectedVersion < 0 || next.version() != expectedVersion + 1) throw new IllegalArgumentException("Unexpected import version");
        int changed = jdbc.sql("""
                UPDATE stockrescue.data_import_run SET status=:status,retry_status=:retry,mapping_revision=:mapping,
                    validation_revision=:validation,preview_digest=:preview,reconciliation_run_id=:reconciliation,
                    duplicate_of_run_id=:duplicateOf,duplicate_semantic_sha256=:duplicateSemantic,
                    warning_count=coalesce(:warnings,warning_count),blocking_count=coalesce(:blocking,blocking_count),version=:nextVersion
                WHERE org_id=:org AND id=:id AND version=:expectedVersion
                """)
                .param("status", next.status().name()).param("retry", next.retryStatus() == null ? null : next.retryStatus().name(), Types.VARCHAR)
                .param("mapping", next.mappingRevision()).param("validation", next.validationRevision())
                .param("preview", next.previewDigest(), Types.BINARY).param("reconciliation", next.reconciliationRunId(), Types.OTHER)
                .param("duplicateOf", next.duplicateOfRunId(), Types.OTHER)
                .param("duplicateSemantic", next.duplicateSemanticSha256(), Types.BINARY)
                .param("warnings", warningCount, Types.INTEGER).param("blocking", blockingCount, Types.INTEGER)
                .param("nextVersion", next.version()).param("org", next.organizationId()).param("id", next.id())
                .param("expectedVersion", expectedVersion).update();
        if (changed != 1) throw new ImportRunConflict();
    }

    public record UploadReplay(UUID runId, byte[] requestDigest) {
        public UploadReplay { requestDigest = requestDigest.clone(); }
        @Override public byte[] requestDigest() { return requestDigest.clone(); }
    }

    public record RunDetail(UUID id, UUID sourceId, UUID storeId, ImportDataset dataset, ImportRunStatus status,
            ImportRunStatus retryStatus, int mappingRevision, int validationRevision, byte[] previewDigest,
            UUID reconciliationRunId, UUID duplicateOfRunId, byte[] duplicateSemanticSha256,
            int sourceRecordCount, String headersJson, String delimiter, long version,
            int warningCount, int blockingCount, java.time.Instant createdAt, java.time.Instant updatedAt, String failureCode,
            boolean previewConfirmed, boolean validationCompletedForCurrentMapping) {
        public RunDetail {
            previewDigest = previewDigest == null ? null : previewDigest.clone();
            duplicateSemanticSha256 = duplicateSemanticSha256 == null ? null : duplicateSemanticSha256.clone();
        }
        @Override public byte[] previewDigest() { return previewDigest == null ? null : previewDigest.clone(); }
        @Override public byte[] duplicateSemanticSha256() {
            return duplicateSemanticSha256 == null ? null : duplicateSemanticSha256.clone();
        }
    }
    public record RunSummary(UUID runId, UUID sourceId, UUID storeId, ImportDataset dataset, ImportRunStatus status,
            long version, int warningCount, int blockingCount, int sourceRecordCount, java.time.Instant createdAt,
            java.time.Instant updatedAt, String fileName, String sourceName, String storeName) { }
}
