package com.stockrescue.dataimports.persistence;

import java.sql.Types;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.stockrescue.dataimports.domain.ImportMapping;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

/** Persistence for immutable mappings, validation findings and dry-run evidence. */
@Repository
public class ImportProcessingRepository {
    private static final int WRITE_PAGE_SIZE = 500;
    private final JdbcTemplate jdbc;
    private final JdbcClient client;
    private final ObjectMapper json;

    public ImportProcessingRepository(JdbcTemplate jdbc, JdbcClient client, ObjectMapper json) {
        this.jdbc = jdbc;
        this.client = client;
        this.json = json;
    }

    public void insertMapping(UUID org, UUID run, int revision, int schemaVersion, ImportMapping mapping,
            byte[] digest, UUID actor, UUID membership, UUID auditEntry) {
        client.sql("""
                INSERT INTO stockrescue.data_import_mapping_revision(org_id,run_id,revision,schema_version,mapping,
                    mapping_sha256,audit_entry_id,created_by_membership_id,created_by_user_id)
                VALUES (:org,:run,:revision,:schema,CAST(:mapping AS jsonb),:digest,:audit,:membership,:actor)
                """)
                .param("org", org).param("run", run).param("revision", revision).param("schema", schemaVersion)
                .param("mapping", json.writeValueAsString(mapping)).param("digest", digest, Types.BINARY)
                .param("audit", auditEntry).param("membership", membership).param("actor", actor).update();
    }

    public Optional<MappingDetail> mapping(UUID org, UUID run, int revision) {
        return client.sql("""
                SELECT schema_version,mapping::text AS mapping_json,mapping_sha256
                FROM stockrescue.data_import_mapping_revision
                WHERE org_id=:org AND run_id=:run AND revision=:revision
                """)
                .param("org", org).param("run", run).param("revision", revision)
                .query((row, index) -> new MappingDetail(revision, row.getInt("schema_version"),
                        json.readValue(row.getString("mapping_json"), ImportMapping.class), row.getBytes("mapping_sha256")))
                .optional();
    }

    public void insertIssues(UUID org, UUID run, int revision, UUID file,
            List<NewIssue> issues) {
        if (issues == null || issues.isEmpty() || issues.size() > WRITE_PAGE_SIZE) throw new IllegalArgumentException("Invalid issue page");
        jdbc.batchUpdate("""
                INSERT INTO stockrescue.data_import_row_issue(id,org_id,run_id,validation_revision,issue_digest,
                    file_id,scan_generation,record_number,field_key,severity,issue_code,safe_message)
                VALUES (?,?,?,?,?, ?,1,?,?,?,?,?)
                """, issues, issues.size(), (statement, issue) -> {
                    statement.setObject(1, issue.id()); statement.setObject(2, org); statement.setObject(3, run);
                    statement.setInt(4, revision); statement.setBytes(5, issue.digest()); statement.setObject(6, file);
                    statement.setInt(7, issue.recordNumber()); statement.setString(8, issue.fieldKey());
                    statement.setString(9, issue.severity()); statement.setString(10, issue.code()); statement.setString(11, issue.safeMessage());
                });
    }

    public List<IssueView> issuePage(UUID org, UUID run, int revision, UUID afterId, int limit,
            String code, String severity, Integer recordNumber, String fieldKey) {
        return client.sql("""
                SELECT id,record_number,field_key,severity,issue_code,safe_message,recorded_at
                FROM stockrescue.data_import_row_issue
                WHERE org_id=:org AND run_id=:run AND validation_revision=:revision
                    AND (CAST(:afterId AS uuid) IS NULL OR id>CAST(:afterId AS uuid))
                    AND (CAST(:code AS varchar) IS NULL OR issue_code=:code)
                    AND (CAST(:severity AS varchar) IS NULL OR severity=:severity)
                    AND (CAST(:recordNumber AS integer) IS NULL OR record_number=:recordNumber)
                    AND (CAST(:fieldKey AS varchar) IS NULL OR field_key=:fieldKey)
                ORDER BY id LIMIT :limit
                """)
                .param("org", org).param("run", run).param("revision", revision)
                .param("afterId", afterId, Types.OTHER).param("limit", limit)
                .param("code", code, Types.VARCHAR).param("severity", severity, Types.VARCHAR)
                .param("recordNumber", recordNumber, Types.INTEGER).param("fieldKey", fieldKey, Types.VARCHAR)
                .query((row, index) -> new IssueView(row.getObject("id", UUID.class), row.getInt("record_number"),
                        row.getString("field_key"), row.getString("severity"), row.getString("issue_code"),
                        row.getString("safe_message"), row.getTimestamp("recorded_at").toInstant())).list();
    }

    public Optional<PreviewManifest> preview(UUID org, UUID run, byte[] digest) {
        return client.sql("""
                SELECT id,mapping_revision,validation_revision,schema_version,preview_digest,normalized_sha256,
                    manifest::text AS manifest_json,record_count,create_count,reuse_count,warning_count
                FROM stockrescue.data_import_preview_manifest
                WHERE org_id=:org AND run_id=:run AND preview_digest=:digest
                """)
                .param("org", org).param("run", run).param("digest", digest, Types.BINARY)
                .query((row, index) -> new PreviewManifest(row.getObject("id", UUID.class), row.getInt("mapping_revision"),
                        row.getInt("validation_revision"), row.getInt("schema_version"), row.getBytes("preview_digest"),
                        row.getBytes("normalized_sha256"), row.getString("manifest_json"), row.getInt("record_count"),
                        row.getInt("create_count"), row.getInt("reuse_count"), row.getInt("warning_count"))).optional();
    }

    public Optional<PreviewManifest> currentPreview(UUID org, UUID run) {
        return client.sql("""
                SELECT m.id,m.mapping_revision,m.validation_revision,m.schema_version,m.preview_digest,m.normalized_sha256,
                    m.manifest::text AS manifest_json,m.record_count,m.create_count,m.reuse_count,m.warning_count
                FROM stockrescue.data_import_run r JOIN stockrescue.data_import_preview_manifest m
                  ON m.org_id=r.org_id AND m.run_id=r.id AND m.preview_digest=r.preview_digest
                WHERE r.org_id=:org AND r.id=:run AND r.status IN ('PREVIEWED','READY_TO_COMMIT')
                """)
                .param("org", org).param("run", run)
                .query((row, index) -> new PreviewManifest(row.getObject("id", UUID.class), row.getInt("mapping_revision"),
                        row.getInt("validation_revision"), row.getInt("schema_version"), row.getBytes("preview_digest"),
                        row.getBytes("normalized_sha256"), row.getString("manifest_json"), row.getInt("record_count"),
                        row.getInt("create_count"), row.getInt("reuse_count"), row.getInt("warning_count"))).optional();
    }

    public void insertPreview(PreviewManifest manifest, UUID org, UUID run, UUID actor, UUID membership, UUID auditEntry) {
        client.sql("""
                INSERT INTO stockrescue.data_import_preview_manifest(id,org_id,run_id,mapping_revision,validation_revision,
                    schema_version,preview_digest,normalized_sha256,manifest,record_count,create_count,reuse_count,
                    warning_count,blocking_count,created_by_membership_id,created_by_user_id,audit_entry_id)
                VALUES (:id,:org,:run,:mapping,:validation,:schema,:digest,:normalized,CAST(:manifest AS jsonb),
                    :records,:creates,:reuses,:warnings,0,:membership,:actor,:audit)
                """)
                .param("id", manifest.id()).param("org", org).param("run", run)
                .param("mapping", manifest.mappingRevision()).param("validation", manifest.validationRevision())
                .param("schema", manifest.schemaVersion()).param("digest", manifest.previewDigest(), Types.BINARY)
                .param("normalized", manifest.normalizedFingerprint(), Types.BINARY).param("manifest", manifest.manifestJson())
                .param("records", manifest.recordCount()).param("creates", manifest.createCount())
                .param("reuses", manifest.reuseCount()).param("warnings", manifest.warningCount())
                .param("membership", membership).param("actor", actor).param("audit", auditEntry).update();
    }

    public void insertPreviewRows(UUID org, UUID run, PreviewManifest manifest, List<PreviewRow> rows) {
        if (rows == null || rows.isEmpty() || rows.size() > WRITE_PAGE_SIZE) throw new IllegalArgumentException("Invalid preview page");
        jdbc.batchUpdate("""
                INSERT INTO stockrescue.data_import_preview_row(org_id,run_id,preview_id,preview_digest,mapping_revision,
                    validation_revision,file_id,scan_generation,record_number,canonical_sha256,logical_identity_sha256,
                    plan_action,resolution_sha256,resolution)
                VALUES (?,?,?,?,?,?,?,1,?,?,?,?,?,CAST(? AS json))
                """, rows, rows.size(), (statement, row) -> {
                    statement.setObject(1, org); statement.setObject(2, run); statement.setObject(3, manifest.id());
                    statement.setBytes(4, manifest.previewDigest()); statement.setInt(5, manifest.mappingRevision());
                    statement.setInt(6, manifest.validationRevision()); statement.setObject(7, row.fileId());
                    statement.setInt(8, row.recordNumber()); statement.setBytes(9, row.canonicalSha256());
                    statement.setBytes(10, row.logicalIdentitySha256()); statement.setString(11, row.planAction());
                    statement.setBytes(12, row.resolutionSha256()); statement.setString(13, row.resolutionJson());
                });
    }

    public boolean previewPayloadRetained(UUID org, UUID run, UUID preview, int expectedRows) {
        return client.sql("SELECT count(*) FROM stockrescue.data_import_preview_row "
                + "WHERE org_id=:org AND run_id=:run AND preview_id=:preview AND resolution IS NOT NULL")
                .param("org", org).param("run", run).param("preview", preview).query(Long.class).single() == expectedRows;
    }

    public List<PreviewRowView> previewRowPage(UUID org, UUID run, UUID previewId, int mappingRevision,
            int validationRevision, int afterRecordNumber, int limit) {
        return client.sql("""
                SELECT p.record_number,p.canonical_sha256,p.logical_identity_sha256,p.plan_action,p.resolution::text AS resolution_json
                FROM stockrescue.data_import_preview_row p JOIN stockrescue.data_import_preview_manifest m
                  ON m.org_id=p.org_id AND m.run_id=p.run_id AND m.id=p.preview_id
                    AND m.preview_digest=p.preview_digest AND m.mapping_revision=p.mapping_revision
                    AND m.validation_revision=p.validation_revision
                WHERE p.org_id=:org AND p.run_id=:run AND p.preview_id=:preview AND p.mapping_revision=:mapping
                    AND p.validation_revision=:validation AND p.resolution IS NOT NULL AND p.record_number>:afterRecord
                ORDER BY p.record_number LIMIT :limit
                """)
                .param("org", org).param("run", run).param("preview", previewId).param("mapping", mappingRevision)
                .param("validation", validationRevision).param("afterRecord", afterRecordNumber).param("limit", limit)
                .query((row, index) -> new PreviewRowView(row.getInt("record_number"), row.getBytes("canonical_sha256"),
                        row.getBytes("logical_identity_sha256"), row.getString("plan_action"), row.getString("resolution_json"))).list();
    }

    public Optional<Confirmation> confirmation(UUID org, UUID run, UUID previewId) {
        return client.sql("""
                SELECT preview_digest,mapping_revision,acknowledged_warnings,confirmed_by_user_id,confirmed_at
                FROM stockrescue.data_import_preview_confirmation WHERE org_id=:org AND run_id=:run AND preview_id=:preview
                """)
                .param("org", org).param("run", run).param("preview", previewId)
                .query((row, index) -> new Confirmation(row.getBytes("preview_digest"), row.getInt("mapping_revision"),
                        row.getBoolean("acknowledged_warnings"), row.getObject("confirmed_by_user_id", UUID.class),
                        row.getTimestamp("confirmed_at").toInstant())).optional();
    }

    public void insertConfirmation(UUID org, UUID run, PreviewManifest preview, boolean acknowledgedWarnings,
            UUID actor, UUID membership, UUID auditEntry) {
        client.sql("""
                INSERT INTO stockrescue.data_import_preview_confirmation(org_id,run_id,preview_id,preview_digest,
                    mapping_revision,acknowledged_warnings,confirmed_by_membership_id,confirmed_by_user_id,audit_entry_id)
                VALUES (:org,:run,:preview,:digest,:mapping,:acknowledged,:membership,:actor,:audit)
                """)
                .param("org", org).param("run", run).param("preview", preview.id())
                .param("digest", preview.previewDigest(), Types.BINARY).param("mapping", preview.mappingRevision())
                .param("acknowledged", acknowledgedWarnings).param("membership", membership)
                .param("actor", actor).param("audit", auditEntry).update();
    }

    public int nextOpeningManifestRevision(UUID org, UUID run) {
        return client.sql("SELECT coalesce(max(revision),0)+1 FROM stockrescue.data_import_manifest WHERE org_id=:org AND run_id=:run")
                .param("org", org).param("run", run).query(Integer.class).single();
    }

    public Optional<OpeningManifest> openingManifest(UUID org, UUID run, byte[] previewDigest) {
        return client.sql("""
                SELECT id,revision,mapping_revision,preview_digest,scope_digest,declared_position_count,
                    declared_physical_units,source_document_type,source_document_reference,cutover_at,
                    store_timezone,complete_physical_scope,physical_counted_by_membership_id,physical_counted_by_user_id
                FROM stockrescue.data_import_manifest WHERE org_id=:org AND run_id=:run AND preview_digest=:digest
                """)
                .param("org", org).param("run", run).param("digest", previewDigest, Types.BINARY)
                .query((row, index) -> new OpeningManifest(row.getObject("id", UUID.class), row.getInt("revision"),
                        row.getInt("mapping_revision"), row.getBytes("preview_digest"), row.getBytes("scope_digest"),
                        row.getInt("declared_position_count"), row.getLong("declared_physical_units"),
                        row.getString("source_document_type"), row.getString("source_document_reference"),
                        row.getTimestamp("cutover_at").toInstant(), row.getString("store_timezone"),
                        row.getBoolean("complete_physical_scope"),
                        row.getObject("physical_counted_by_membership_id", UUID.class),
                        row.getObject("physical_counted_by_user_id", UUID.class))).optional();
    }

    public void insertOpeningManifest(UUID org, UUID run, UUID store, int revision, int mappingRevision,
            byte[] previewDigest, byte[] scopeDigest, int positionCount, long physicalUnits,
            String documentType, String documentReference, String storeTimezone, boolean completePhysicalScope,
            UUID membership, UUID actor, java.time.Instant cutoverAt) {
        client.sql("""
                INSERT INTO stockrescue.data_import_manifest(id,org_id,run_id,store_id,revision,mapping_revision,
                    preview_digest,scope_digest,declared_position_count,declared_physical_units,source_document_type,
                    source_document_reference,store_timezone,complete_physical_scope,physical_counted_by_membership_id,
                    physical_counted_by_user_id,cutover_at)
                VALUES (:id,:org,:run,:store,:revision,:mapping,:preview,:scope,:positions,:units,:documentType,
                    :documentReference,:timezone,:complete,:membership,:actor,:cutoverAt)
                """)
                .param("id", UUID.randomUUID()).param("org", org).param("run", run).param("store", store)
                .param("revision", revision).param("mapping", mappingRevision).param("preview", previewDigest, Types.BINARY)
                .param("scope", scopeDigest, Types.BINARY).param("positions", positionCount).param("units", physicalUnits)
                .param("documentType", documentType).param("documentReference", documentReference)
                .param("timezone", storeTimezone).param("complete", completePhysicalScope)
                .param("membership", membership).param("actor", actor)
                .param("cutoverAt", java.sql.Timestamp.from(cutoverAt)).update();
    }

    public Optional<CutoverApproval> cutoverApproval(UUID org, UUID run, byte[] previewDigest) {
        return client.sql("""
                SELECT id,manifest_id,preview_digest,scope_digest,approved_by_membership_id,approved_by_user_id,
                    confirmed,approved_at
                FROM stockrescue.data_import_cutover_approval
                WHERE org_id=:org AND run_id=:run AND preview_digest=:digest
                """)
                .param("org", org).param("run", run).param("digest", previewDigest, Types.BINARY)
                .query((row, index) -> new CutoverApproval(row.getObject("id", UUID.class),
                        row.getObject("manifest_id", UUID.class), row.getBytes("preview_digest"),
                        row.getBytes("scope_digest"), row.getObject("approved_by_membership_id", UUID.class),
                        row.getObject("approved_by_user_id", UUID.class), row.getBoolean("confirmed"),
                        row.getTimestamp("approved_at").toInstant())).optional();
    }

    public void insertCutoverApproval(UUID id, UUID org, UUID run, OpeningManifest manifest,
            UUID membership, UUID actor, UUID auditEntry) {
        client.sql("""
                INSERT INTO stockrescue.data_import_cutover_approval(id,org_id,run_id,manifest_id,manifest_revision,
                    mapping_revision,preview_digest,scope_digest,approved_by_membership_id,approved_by_user_id,
                    audit_entry_id,confirmed)
                VALUES (:id,:org,:run,:manifest,:manifestRevision,:mapping,:preview,:scope,:membership,:actor,:audit,TRUE)
                """)
                .param("id", id).param("org", org).param("run", run).param("manifest", manifest.id())
                .param("manifestRevision", manifest.revision()).param("mapping", manifest.mappingRevision())
                .param("preview", manifest.previewDigest(), Types.BINARY).param("scope", manifest.scopeDigest(), Types.BINARY)
                .param("membership", membership).param("actor", actor).param("audit", auditEntry).update();
    }

    public record MappingDetail(int revision, int schemaVersion, ImportMapping mapping, byte[] digest) {
        public MappingDetail { digest = digest.clone(); }
        @Override public byte[] digest() { return digest.clone(); }
    }
    public record NewIssue(UUID id, int recordNumber, String fieldKey, String severity, String code,
            String safeMessage, byte[] digest) {
        public NewIssue { digest = digest.clone(); }
        @Override public byte[] digest() { return digest.clone(); }
    }
    public record IssueView(UUID id, int recordNumber, String fieldKey, String severity, String code,
            String safeMessage, java.time.Instant recordedAt) { }
    public record PreviewManifest(UUID id, int mappingRevision, int validationRevision, int schemaVersion,
            byte[] previewDigest, byte[] normalizedFingerprint, String manifestJson, int recordCount, int createCount,
            int reuseCount, int warningCount) {
        public PreviewManifest { previewDigest = previewDigest.clone(); normalizedFingerprint = normalizedFingerprint.clone(); }
        @Override public byte[] previewDigest() { return previewDigest.clone(); }
        @Override public byte[] normalizedFingerprint() { return normalizedFingerprint.clone(); }
    }
    public record PreviewRow(UUID fileId, int recordNumber, byte[] canonicalSha256, byte[] logicalIdentitySha256,
            byte[] resolutionSha256, String planAction, String resolutionJson) {
        public PreviewRow {
            canonicalSha256 = canonicalSha256.clone(); logicalIdentitySha256 = logicalIdentitySha256.clone();
            resolutionSha256 = resolutionSha256.clone();
        }
        @Override public byte[] canonicalSha256() { return canonicalSha256.clone(); }
        @Override public byte[] logicalIdentitySha256() { return logicalIdentitySha256.clone(); }
        @Override public byte[] resolutionSha256() { return resolutionSha256.clone(); }
    }
    public record PreviewRowView(int recordNumber, byte[] canonicalSha256, byte[] logicalIdentitySha256,
            String planAction, String resolutionJson) { }
    public record Confirmation(byte[] previewDigest, int mappingRevision, boolean acknowledgedWarnings,
            UUID confirmedByUserId, java.time.Instant confirmedAt) { }
    public record OpeningManifest(UUID id, int revision, int mappingRevision, byte[] previewDigest, byte[] scopeDigest,
            int declaredPositionCount, long declaredPhysicalUnits, String sourceDocumentType,
            String sourceDocumentReference, java.time.Instant cutoverAt, String storeTimezone,
            boolean completePhysicalScope, UUID countedByMembershipId, UUID countedByUserId) {
        public OpeningManifest { previewDigest = previewDigest.clone(); scopeDigest = scopeDigest.clone(); }
        @Override public byte[] previewDigest() { return previewDigest.clone(); }
        @Override public byte[] scopeDigest() { return scopeDigest.clone(); }
    }
    public record CutoverApproval(UUID id, UUID manifestId, byte[] previewDigest, byte[] scopeDigest,
            UUID membershipId, UUID userId, boolean confirmed, java.time.Instant approvedAt) {
        public CutoverApproval { previewDigest = previewDigest.clone(); scopeDigest = scopeDigest.clone(); }
        @Override public byte[] previewDigest() { return previewDigest.clone(); }
        @Override public byte[] scopeDigest() { return scopeDigest.clone(); }
    }
}
