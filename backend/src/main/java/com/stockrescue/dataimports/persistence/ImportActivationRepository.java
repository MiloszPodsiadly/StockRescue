package com.stockrescue.dataimports.persistence;

import java.sql.Types;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.List;

import com.stockrescue.dataimports.domain.ImportDataset;
import com.stockrescue.dataimports.persistence.ImportProcessingRepository.CutoverApproval;
import com.stockrescue.dataimports.persistence.ImportProcessingRepository.OpeningManifest;
import com.stockrescue.inventory.application.InventoryCommands.OpeningBalancePosition;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

/** Tenant-qualified persistence for canonical source bindings and durable activation facts. */
@Repository
public class ImportActivationRepository {
    public static final int CUTOVER_COUNT_LINE_BATCH_SIZE = 500;
    private final JdbcTemplate jdbcTemplate;
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public ImportActivationRepository(JdbcTemplate jdbcTemplate, JdbcClient jdbc, ObjectMapper json) {
        this.jdbcTemplate = jdbcTemplate;
        this.jdbc = jdbc;
        this.json = json;
    }

    public IdentityClaim bind(UUID organization, UUID source, ImportDataset dataset, String externalId,
            String entityType, UUID entityId, UUID run, UUID file, int recordNumber, int mappingRevision,
            int schemaVersion, byte[] rawSha256, byte[] normalizedSha256) {
        var current = identity(organization, source, dataset, externalId, true);
        if (current.isPresent()) {
            var existing = current.orElseThrow();
            verify(existing, entityType, entityId, normalizedSha256);
            if (existing.latestRevision() >= 1_000_000) throw conflict();
            int provenanceRevision = existing.latestRevision() + 1;
            insertProvenance(organization, existing.id(), source, dataset, run, file, recordNumber,
                    provenanceRevision, mappingRevision, schemaVersion, rawSha256, normalizedSha256);
            return new IdentityClaim(existing.id(), false, provenanceRevision);
        }

        UUID identityId = UUID.randomUUID();
        int inserted = jdbc.sql("""
                INSERT INTO stockrescue.data_import_source_identity(id,org_id,source_id,dataset_type,external_id)
                VALUES (:id,:org,:source,:dataset,:externalId)
                ON CONFLICT (org_id,source_id,dataset_type,external_id) DO NOTHING
                """).param("id", identityId).param("org", organization).param("source", source)
                .param("dataset", dataset.name()).param("externalId", externalId).update();
        if (inserted == 0) {
            var raced = identity(organization, source, dataset, externalId, true)
                    .orElseThrow(() -> new IllegalStateException("Source identity conflict disappeared"));
            verify(raced, entityType, entityId, normalizedSha256);
            if (raced.latestRevision() >= 1_000_000) throw conflict();
            int provenanceRevision = raced.latestRevision() + 1;
            insertProvenance(organization, raced.id(), source, dataset, run, file, recordNumber,
                    provenanceRevision, mappingRevision, schemaVersion, rawSha256, normalizedSha256);
            return new IdentityClaim(raced.id(), false, provenanceRevision);
        }

        insertProvenance(organization, identityId, source, dataset, run, file, recordNumber,
                1, mappingRevision, schemaVersion, rawSha256, normalizedSha256);
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_identity_binding(org_id,source_identity_id,entity_type,store_id,product_id,lot_id)
                VALUES (:org,:identity,:type,:store,:product,:lot)
                """).param("org", organization).param("identity", identityId).param("type", entityType)
                .param("store", "STORE".equals(entityType) ? entityId : null, Types.OTHER)
                .param("product", "PRODUCT".equals(entityType) ? entityId : null, Types.OTHER)
                .param("lot", "LOT".equals(entityType) ? entityId : null, Types.OTHER).update();
        return new IdentityClaim(identityId, true, 1);
    }

    /** Reserves immutable provenance for analytical observations without inventing a catalog binding. */
    public IdentityClaim reserveObservation(UUID organization, UUID source, ImportDataset dataset, String externalId,
            UUID run, UUID file, int recordNumber, int mappingRevision, int schemaVersion,
            byte[] rawSha256, byte[] normalizedSha256) {
        if (dataset != ImportDataset.DAILY_SALES && dataset != ImportDataset.AVAILABILITY) {
            throw new IllegalArgumentException("Only historical observations use an unbound source identity");
        }
        var current = identity(organization, source, dataset, externalId, true);
        if (current.isPresent()) {
            var existing = current.orElseThrow();
            if (existing.entityType() != null || existing.canonicalEntityId() != null || existing.latestRevision() == null) {
                throw sourceIdentityConflict();
            }
            if (existing.latestRevision() >= 1_000_000) throw conflict();
            int provenanceRevision = existing.latestRevision() + 1;
            insertProvenance(organization, existing.id(), source, dataset, run, file, recordNumber,
                    provenanceRevision, mappingRevision, schemaVersion, rawSha256, normalizedSha256);
            return new IdentityClaim(existing.id(), false, provenanceRevision);
        }

        UUID identityId = UUID.randomUUID();
        int inserted = jdbc.sql("""
                INSERT INTO stockrescue.data_import_source_identity(id,org_id,source_id,dataset_type,external_id)
                VALUES (:id,:org,:source,:dataset,:externalId)
                ON CONFLICT (org_id,source_id,dataset_type,external_id) DO NOTHING
                """).param("id", identityId).param("org", organization).param("source", source)
                .param("dataset", dataset.name()).param("externalId", externalId).update();
        if (inserted == 0) {
            var raced = identity(organization, source, dataset, externalId, true)
                    .orElseThrow(() -> new IllegalStateException("Observation identity conflict disappeared"));
            if (raced.entityType() != null || raced.canonicalEntityId() != null || raced.latestRevision() == null) {
                throw sourceIdentityConflict();
            }
            if (raced.latestRevision() >= 1_000_000) throw conflict();
            int provenanceRevision = raced.latestRevision() + 1;
            insertProvenance(organization, raced.id(), source, dataset, run, file, recordNumber,
                    provenanceRevision, mappingRevision, schemaVersion, rawSha256, normalizedSha256);
            return new IdentityClaim(raced.id(), false, provenanceRevision);
        }
        insertProvenance(organization, identityId, source, dataset, run, file, recordNumber,
                1, mappingRevision, schemaVersion, rawSha256, normalizedSha256);
        return new IdentityClaim(identityId, true, 1);
    }

    private void insertProvenance(UUID organization, UUID identity, UUID source, ImportDataset dataset,
            UUID run, UUID file, int recordNumber, int revision, int mappingRevision, int schemaVersion,
            byte[] rawSha256, byte[] normalizedSha256) {
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_provenance(org_id,source_identity_id,source_id,dataset_type,revision,
                    run_id,file_id,scan_generation,record_number,mapping_revision,schema_version,raw_sha256,normalized_sha256)
                VALUES (:org,:identity,:source,:dataset,:revision,:run,:file,1,:record,:mapping,:schema,:raw,:normalized)
                """).param("org", organization).param("identity", identity).param("source", source)
                .param("dataset", dataset.name()).param("revision", revision).param("run", run).param("file", file)
                .param("record", recordNumber).param("mapping", mappingRevision).param("schema", schemaVersion)
                .param("raw", rawSha256, Types.BINARY).param("normalized", normalizedSha256, Types.BINARY).update();
    }

    public Optional<StoredOutcome> outcome(UUID organization, UUID run) {
        return jdbc.sql("""
                SELECT preview_digest,manifest_id,expected_run_version,count_manifest_id,approval_id,
                    outcome::text AS outcome_json,activated_at,audit_entry_id
                FROM stockrescue.data_import_activation_outcome WHERE org_id=:org AND run_id=:run
                """).param("org", organization).param("run", run)
                .query((row, index) -> new StoredOutcome(row.getBytes("preview_digest"),
                        row.getObject("manifest_id", UUID.class), row.getLong("expected_run_version"),
                        row.getObject("count_manifest_id", UUID.class), row.getObject("approval_id", UUID.class),
                        row.getString("outcome_json"), row.getTimestamp("activated_at").toInstant(),
                        row.getObject("audit_entry_id", UUID.class))).optional();
    }

    /** Serializes equivalent activations across different runs with one tenant/source/scope claim. */
    public UUID claimSemanticActivation(UUID organization, UUID source, ImportDataset dataset, UUID store,
            byte[] semanticSha256, UUID run) {
        if (semanticSha256 == null || semanticSha256.length != 32) {
            throw new IllegalArgumentException("Semantic identity must be SHA-256");
        }
        int inserted = jdbc.sql("""
                INSERT INTO stockrescue.data_import_semantic_activation
                    (org_id,source_id,dataset_type,store_id,semantic_sha256,run_id)
                VALUES (:org,:source,:dataset,:store,:semantic,:run)
                ON CONFLICT DO NOTHING
                """).param("org", organization).param("source", source).param("dataset", dataset.name())
                .param("store", store, Types.OTHER).param("semantic", semanticSha256, Types.BINARY)
                .param("run", run).update();
        if (inserted == 1) return run;
        return jdbc.sql("""
                SELECT run_id FROM stockrescue.data_import_semantic_activation
                WHERE org_id=:org AND source_id=:source AND dataset_type=:dataset
                    AND store_id IS NOT DISTINCT FROM :store AND semantic_sha256=:semantic
                """).param("org", organization).param("source", source).param("dataset", dataset.name())
                .param("store", store, Types.OTHER).param("semantic", semanticSha256, Types.BINARY)
                .query(UUID.class).optional().orElseThrow(() ->
                        new IllegalStateException("Semantic activation claim conflict had no matching scope"));
    }

    public Optional<byte[]> semanticSha256(UUID organization, UUID run) {
        return jdbc.sql("""
                SELECT semantic_sha256 FROM stockrescue.data_import_semantic_activation
                WHERE org_id=:org AND run_id=:run
                """).param("org", organization).param("run", run)
                .query((row, index) -> row.getBytes("semantic_sha256")).optional();
    }

    public void insertOutcome(UUID organization, UUID run, UUID store, UUID manifest, long expectedRunVersion,
            byte[] previewDigest, Map<String, ?> outcome,
            UUID auditEntry, UUID membership, UUID actor) {
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_activation_outcome(org_id,run_id,store_id,approval_id,manifest_id,
                    expected_run_version,count_manifest_id,preview_digest,scope_digest,outcome,audit_entry_id,
                    activated_by_membership_id,activated_by_user_id)
                VALUES (:org,:run,:store,NULL,:manifest,:expectedVersion,NULL,:preview,NULL,
                    CAST(:outcome AS jsonb),:audit,:membership,:actor)
                """).param("org", organization).param("run", run).param("store", store, Types.OTHER)
                .param("manifest",manifest).param("expectedVersion",expectedRunVersion)
                .param("preview", previewDigest, Types.BINARY).param("outcome", json.writeValueAsString(outcome))
                .param("audit", auditEntry).param("membership", membership).param("actor", actor).update();
    }

    public void insertOpeningOutcome(UUID organization, UUID run, UUID store, UUID manifest, long expectedRunVersion,
            UUID countManifest, UUID approval, byte[] previewDigest, byte[] scopeDigest, Map<String, ?> outcome,
            UUID auditEntry, UUID membership, UUID actor) {
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_activation_outcome(org_id,run_id,store_id,approval_id,manifest_id,
                    expected_run_version,count_manifest_id,preview_digest,scope_digest,outcome,audit_entry_id,
                    activated_by_membership_id,activated_by_user_id)
                VALUES (:org,:run,:store,:approval,:manifest,:expectedVersion,:countManifest,:preview,:scope,
                    CAST(:outcome AS jsonb),:audit,:membership,:actor)
                """).param("org", organization).param("run", run).param("store", store).param("approval", approval)
                .param("manifest",manifest).param("expectedVersion",expectedRunVersion).param("countManifest",countManifest)
                .param("preview", previewDigest, Types.BINARY).param("scope", scopeDigest, Types.BINARY)
                .param("outcome", json.writeValueAsString(outcome)).param("audit", auditEntry)
                .param("membership", membership).param("actor", actor).update();
    }

    public void insertCutoverActivation(UUID id, UUID organization, UUID run, UUID store,
            OpeningManifest manifest, CutoverApproval approval, UUID commandId, UUID movementId,
            UUID reconciliationRunId, UUID activationAudit, UUID actorMembership, UUID actor) {
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_cutover_activation(id,org_id,run_id,store_id,manifest_id,
                    approval_id,preview_digest,scope_digest,inventory_command_id,movement_id,reconciliation_run_id,
                    source_document_type,source_document_reference,store_timezone,cutover_at,complete_physical_scope,
                    declared_position_count,declared_physical_units,physical_counted_by_membership_id,
                    physical_counted_by_user_id,approved_by_membership_id,approved_by_user_id,
                    activated_by_membership_id,activated_by_user_id,audit_entry_id)
                VALUES (:id,:org,:run,:store,:manifest,:approval,:preview,:scope,:command,:movement,:reconciliation,
                    :documentType,:documentReference,:timezone,:cutoverAt,:complete,:positions,:units,:countMember,
                    :countActor,:approvedMember,:approvedActor,:activatedMember,:activatedActor,:audit)
                """).param("id", id).param("org", organization).param("run", run).param("store", store)
                .param("manifest", manifest.id()).param("approval", approval.id())
                .param("preview", manifest.previewDigest(), Types.BINARY).param("scope", manifest.scopeDigest(), Types.BINARY)
                .param("command", commandId).param("movement", movementId).param("reconciliation", reconciliationRunId)
                .param("documentType", manifest.sourceDocumentType()).param("documentReference", manifest.sourceDocumentReference())
                .param("timezone", manifest.storeTimezone())
                .param("cutoverAt", java.sql.Timestamp.from(manifest.cutoverAt()))
                .param("complete", manifest.completePhysicalScope()).param("positions", manifest.declaredPositionCount())
                .param("units", manifest.declaredPhysicalUnits()).param("countMember", manifest.countedByMembershipId())
                .param("countActor", manifest.countedByUserId()).param("approvedMember", approval.membershipId())
                .param("approvedActor", approval.userId()).param("activatedMember", actorMembership)
                .param("activatedActor", actor).param("audit", activationAudit).update();
    }

    public void insertCutoverCountLines(UUID organization, UUID run, UUID store, UUID activation,
            UUID movementId, java.util.List<CutoverCountLine> lines) {
        if(lines==null || lines.isEmpty() || lines.size()>CUTOVER_COUNT_LINE_BATCH_SIZE)
            throw new IllegalArgumentException("Invalid cutover count page");
        jdbcTemplate.batchUpdate("""
                INSERT INTO stockrescue.data_import_cutover_count_line(org_id,store_id,activation_id,run_id,file_id,
                    scan_generation,record_number,position_id,location_id,product_id,lot_id,movement_id,
                    counted_quantity,source_reference)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, lines, lines.size(), (statement,line)->{
                    statement.setObject(1,organization);statement.setObject(2,store);statement.setObject(3,activation);
                    statement.setObject(4,run);statement.setObject(5,line.fileId());statement.setInt(6,line.scanGeneration());
                    statement.setInt(7,line.recordNumber());statement.setObject(8,line.positionId());
                    statement.setObject(9,line.locationId());statement.setObject(10,line.productId());
                    statement.setObject(11,line.lotId());statement.setObject(12,movementId);
                    statement.setLong(13,line.quantity());statement.setString(14,line.sourceReference());
                });
    }

    public void insertOutboxEvent(UUID eventId, UUID organization, UUID run, String payload) {
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_outbox_event(id,org_id,run_id,event_type,schema_version,payload,correlation_id)
                VALUES (:id,:org,:run,'ImportActivated',1,CAST(:payload AS jsonb),:correlation)
                """).param("id", eventId).param("org", organization).param("run", run)
                .param("payload", payload).param("correlation", MDC.get("correlationId"), Types.VARCHAR).update();
    }

    private Optional<BoundIdentity> identity(UUID organization, UUID source, ImportDataset dataset,
            String externalId, boolean lock) {
        var identityId = jdbc.sql("""
                SELECT id FROM stockrescue.data_import_source_identity
                WHERE org_id=:org AND source_id=:source AND dataset_type=:dataset AND external_id=:externalId
                """ + (lock ? " FOR UPDATE" : ""))
                .param("org", organization).param("source", source).param("dataset", dataset.name())
                .param("externalId", externalId).query(UUID.class).optional();
        if (identityId.isEmpty()) return Optional.empty();
        return jdbc.sql("""
                SELECT i.id,b.entity_type,coalesce(b.store_id,b.product_id,b.lot_id) AS canonical_entity_id,
                    latest.revision AS latest_revision,latest.normalized_sha256
                FROM stockrescue.data_import_source_identity i
                LEFT JOIN stockrescue.data_import_identity_binding b
                    ON b.org_id=i.org_id AND b.source_identity_id=i.id
                LEFT JOIN LATERAL (
                    SELECT p.revision,p.normalized_sha256 FROM stockrescue.data_import_provenance p
                    WHERE p.org_id=i.org_id AND p.source_identity_id=i.id ORDER BY p.revision DESC LIMIT 1
                ) latest ON TRUE
                WHERE i.org_id=:org AND i.id=:identity
                """).param("org", organization).param("identity", identityId.orElseThrow())
                .query((row, index) -> new BoundIdentity(row.getObject("id", UUID.class), row.getString("entity_type"),
                        row.getObject("canonical_entity_id", UUID.class), row.getObject("latest_revision", Integer.class),
                        row.getBytes("normalized_sha256"))).optional();
    }

    private static IdentityClaim verify(BoundIdentity current, String entityType, UUID entityId, byte[] normalizedSha256) {
        if (current.entityType() == null || current.canonicalEntityId() == null || current.latestRevision() == null
                || current.normalizedSha256() == null
                || !current.entityType().equals(entityType) || !current.canonicalEntityId().equals(entityId)
                || !java.security.MessageDigest.isEqual(current.normalizedSha256(), normalizedSha256)) {
            throw sourceIdentityConflict();
        }
        return new IdentityClaim(current.id(), false);
    }

    private static com.stockrescue.dataimports.application.ImportFailure conflict() {
        return new com.stockrescue.dataimports.application.ImportFailure(
                com.stockrescue.dataimports.application.ImportFailure.Kind.CONFLICT);
    }

    private static com.stockrescue.dataimports.application.ImportFailure sourceIdentityConflict() {
        return new com.stockrescue.dataimports.application.ImportFailure(
                com.stockrescue.dataimports.application.ImportFailure.Kind.SOURCE_IDENTITY_CONFLICT);
    }

    public record IdentityClaim(UUID identityId, boolean created, int provenanceRevision) {
        public IdentityClaim(UUID identityId, boolean created) { this(identityId, created, 0); }
    }
    private record BoundIdentity(UUID id, String entityType, UUID canonicalEntityId, Integer latestRevision, byte[] normalizedSha256) { }
    public record StoredOutcome(byte[] previewDigest, UUID manifestId, long expectedRunVersion,
            UUID countManifestId, UUID approvalId, String outcomeJson, Instant activatedAt, UUID auditEntryId) {
        public StoredOutcome { previewDigest = previewDigest.clone(); }
        @Override public byte[] previewDigest() { return previewDigest.clone(); }
    }
    public record CutoverCountLine(UUID fileId,int scanGeneration,int recordNumber,UUID positionId,
            UUID locationId,UUID productId,UUID lotId,long quantity,String sourceReference) { }
}
