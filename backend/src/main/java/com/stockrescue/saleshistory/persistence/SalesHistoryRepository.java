package com.stockrescue.saleshistory.persistence;

import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.stockrescue.saleshistory.domain.ObservationKind;
import com.stockrescue.saleshistory.domain.SalesHistoryObservation;
import com.stockrescue.saleshistory.domain.SalesHistoryObservation.Quality;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class SalesHistoryRepository {
    private static final String OBSERVATION_COLUMNS = """
            o.id,o.org_id,o.dataset_type,o.store_id,o.product_id,o.business_date,o.store_timezone,
            o.source_id,o.source_identity_id,r.revision,r.sold_quantity,r.in_stock_flag,r.source_reference,
            r.quality_flag,r.known_at,r.supersedes_revision,r.corrected_by_user_id,r.correction_reason,
            origin.provenance_revision,origin.import_run_id AS source_run_id,origin.file_id AS source_file_id,
            origin.record_number AS source_record_number,origin.mapping_revision AS source_mapping_revision,
            source_provenance.schema_version AS source_schema_version,
            encode(source_provenance.raw_sha256,'hex') AS source_raw_sha256,
            encode(source_provenance.normalized_sha256,'hex') AS source_normalized_sha256
            """;
    private static final String ORIGINAL_PROVENANCE = """
            JOIN stockrescue.sales_history_revision origin
                ON origin.org_id=o.org_id AND origin.observation_id=o.id AND origin.revision=1
            JOIN stockrescue.data_import_provenance source_provenance
                ON source_provenance.org_id=origin.org_id AND source_provenance.source_identity_id=origin.source_identity_id
                    AND source_provenance.revision=origin.provenance_revision
            """;
    private static final String LATEST_REVISION = """
            JOIN LATERAL (
                SELECT revision,sold_quantity,in_stock_flag,source_reference,quality_flag,known_at,
                    supersedes_revision,corrected_by_user_id,correction_reason
                FROM stockrescue.sales_history_revision r
                WHERE r.org_id=o.org_id AND r.observation_id=o.id
                ORDER BY r.revision DESC LIMIT 1
            ) r ON TRUE
            """;

    private final JdbcClient jdbc;

    public SalesHistoryRepository(JdbcClient jdbc) { this.jdbc = jdbc; }

    public void lockBusinessIdentity(UUID organization, ObservationKind kind, UUID store, UUID product, LocalDate date) {
        String key = organization + ":sales-history:" + kind + ":" + store + ":" + product + ":" + date;
        jdbc.sql("SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtextextended(:key,0))) AS locked")
                .param("key", key).query(Integer.class).single();
    }

    public Optional<SalesHistoryObservation> byBusinessIdentity(UUID organization, ObservationKind kind,
            UUID store, UUID product, LocalDate date, boolean lock) {
        return jdbc.sql("SELECT " + OBSERVATION_COLUMNS + " FROM stockrescue.sales_history_observation o "
                        + ORIGINAL_PROVENANCE + LATEST_REVISION + " WHERE o.org_id=:org AND o.dataset_type=:kind AND o.store_id=:store"
                        + " AND o.product_id=:product AND o.business_date=:date" + (lock ? " FOR UPDATE OF o" : ""))
                .param("org", organization).param("kind", kind.name()).param("store", store).param("product", product)
                .param("date", date, Types.DATE).query((row, index) -> observation(row)).optional();
    }

    public Optional<SalesHistoryObservation> byId(UUID organization, UUID id, boolean lock) {
        return jdbc.sql("SELECT " + OBSERVATION_COLUMNS + " FROM stockrescue.sales_history_observation o "
                        + ORIGINAL_PROVENANCE + LATEST_REVISION + " WHERE o.org_id=:org AND o.id=:id" + (lock ? " FOR UPDATE OF o" : ""))
                .param("org", organization).param("id", id).query((row, index) -> observation(row)).optional();
    }

    public Optional<SalesHistoryObservation> revision(UUID organization, UUID observation, int revision) {
        return jdbc.sql("""
                SELECT o.id,o.org_id,o.dataset_type,o.store_id,o.product_id,o.business_date,o.store_timezone,
                    o.source_id,o.source_identity_id,r.revision,r.sold_quantity,r.in_stock_flag,r.source_reference,
                    r.quality_flag,r.known_at,r.supersedes_revision,r.corrected_by_user_id,r.correction_reason,
                    origin.provenance_revision,origin.import_run_id AS source_run_id,origin.file_id AS source_file_id,
                    origin.record_number AS source_record_number,origin.mapping_revision AS source_mapping_revision,
                    source_provenance.schema_version AS source_schema_version,
                    encode(source_provenance.raw_sha256,'hex') AS source_raw_sha256,
                    encode(source_provenance.normalized_sha256,'hex') AS source_normalized_sha256
                FROM stockrescue.sales_history_observation o
                JOIN stockrescue.sales_history_revision origin
                    ON origin.org_id=o.org_id AND origin.observation_id=o.id AND origin.revision=1
                JOIN stockrescue.data_import_provenance source_provenance
                    ON source_provenance.org_id=origin.org_id AND source_provenance.source_identity_id=origin.source_identity_id
                        AND source_provenance.revision=origin.provenance_revision
                JOIN stockrescue.sales_history_revision r ON r.org_id=o.org_id AND r.observation_id=o.id
                WHERE o.org_id=:org AND o.id=:observation AND r.revision=:revision
                """).param("org", organization).param("observation", observation).param("revision", revision)
                .query((row, index) -> observation(row)).optional();
    }

    public ReferenceState lockActiveReferences(UUID organization, UUID store, UUID product) {
        var storeState = jdbc.sql("SELECT zone_id,active,version FROM stockrescue.store WHERE org_id=:org AND id=:store FOR SHARE")
                .param("org", organization).param("store", store)
                .query((row, index) -> new StoreReference(row.getString("zone_id"), row.getBoolean("active"), row.getLong("version")))
                .optional();
        var productState = jdbc.sql("SELECT active,version FROM stockrescue.product WHERE org_id=:org AND id=:product FOR SHARE")
                .param("org", organization).param("product", product)
                .query((row, index) -> new ProductReference(row.getBoolean("active"), row.getLong("version"))).optional();
        if (storeState.isEmpty() || productState.isEmpty()) return null;
        return new ReferenceState(storeState.orElseThrow().timezone(), storeState.orElseThrow().active(),
                storeState.orElseThrow().version(), productState.orElseThrow().active(), productState.orElseThrow().version());
    }

    public void insertObservation(UUID organization, UUID id, ObservationKind kind, UUID store, UUID product,
            LocalDate date, String timezone, UUID source, UUID sourceIdentity, UUID run) {
        jdbc.sql("""
                INSERT INTO stockrescue.sales_history_observation(id,org_id,dataset_type,store_id,product_id,
                    business_date,store_timezone,source_id,source_identity_id,created_by_run_id)
                VALUES (:id,:org,:kind,:store,:product,:date,:timezone,:source,:identity,:run)
                """).param("id", id).param("org", organization).param("kind", kind.name()).param("store", store)
                .param("product", product).param("date", date, Types.DATE).param("timezone", timezone)
                .param("source", source).param("identity", sourceIdentity).param("run", run).update();
    }

    public void insertImportedRevision(UUID organization, UUID observation, int revision, ObservationKind kind,
            Long soldQuantity, Boolean inStock, String sourceReference, UUID sourceIdentity, int provenanceRevision,
            UUID run, UUID file, int recordNumber, int mappingRevision) {
        jdbc.sql("""
                INSERT INTO stockrescue.sales_history_revision(org_id,observation_id,revision,dataset_type,
                    sold_quantity,in_stock_flag,source_reference,quality_flag,source_identity_id,provenance_revision,import_run_id,
                    file_id,scan_generation,record_number,mapping_revision)
                VALUES (:org,:observation,:revision,:kind,:quantity,:inStock,:reference,'SOURCE_REPORTED',
                    :identity,:provenanceRevision,:run,:file,1,:record,:mapping)
                """).param("org", organization).param("observation", observation).param("revision", revision)
                .param("kind", kind.name()).param("quantity", soldQuantity, Types.BIGINT)
                .param("inStock", inStock, Types.BOOLEAN).param("reference", sourceReference)
                .param("identity", sourceIdentity).param("provenanceRevision", provenanceRevision)
                .param("run", run).param("file", file)
                .param("record", recordNumber).param("mapping", mappingRevision).update();
    }

    public Optional<CorrectionReplay> correctionReplay(UUID organization, UUID requestId) {
        return jdbc.sql("""
                SELECT observation_id,revision,request_digest FROM stockrescue.sales_history_revision
                WHERE org_id=:org AND correction_request_id=:request
                """).param("org", organization).param("request", requestId)
                .query((row, index) -> new CorrectionReplay(row.getObject("observation_id", UUID.class),
                        row.getInt("revision"), row.getBytes("request_digest"))).optional();
    }

    public void insertCorrection(UUID organization, UUID observation, int revision, ObservationKind kind,
            Long soldQuantity, Boolean inStock, String sourceReference, UUID sourceIdentity, int supersedesRevision,
            UUID actorUser, UUID membership, UUID requestId, byte[] requestDigest, String reason, UUID auditEntry) {
        jdbc.sql("""
                INSERT INTO stockrescue.sales_history_revision(org_id,observation_id,revision,dataset_type,
                    sold_quantity,in_stock_flag,source_reference,quality_flag,source_identity_id,supersedes_revision,
                    corrected_by_membership_id,corrected_by_user_id,correction_request_id,request_digest,
                    correction_reason,audit_entry_id)
                VALUES (:org,:observation,:revision,:kind,:quantity,:inStock,:reference,'CORRECTED',:identity,
                    :supersedes,:membership,:actor,:request,:digest,:reason,:audit)
                """).param("org", organization).param("observation", observation).param("revision", revision)
                .param("kind", kind.name()).param("quantity", soldQuantity, Types.BIGINT)
                .param("inStock", inStock, Types.BOOLEAN).param("reference", sourceReference)
                .param("identity", sourceIdentity)
                .param("supersedes", supersedesRevision).param("membership", membership).param("actor", actorUser)
                .param("request", requestId).param("digest", requestDigest, Types.BINARY).param("reason", reason)
                .param("audit", auditEntry).update();
    }

    public Page page(UUID organization, ObservationKind kind, UUID store, LocalDate from, LocalDate to,
            Instant asKnownAt, LocalDate afterDate, UUID afterId, int limit) {
        var items = jdbc.sql("""
                SELECT o.id,o.org_id,o.dataset_type,o.store_id,o.product_id,o.business_date,o.store_timezone,
                    o.source_id,o.source_identity_id,r.revision,r.sold_quantity,r.in_stock_flag,r.source_reference,
                    r.quality_flag,r.known_at,r.supersedes_revision,r.corrected_by_user_id,r.correction_reason,
                    origin.provenance_revision,origin.import_run_id AS source_run_id,origin.file_id AS source_file_id,
                    origin.record_number AS source_record_number,origin.mapping_revision AS source_mapping_revision,
                    source_provenance.schema_version AS source_schema_version,
                    encode(source_provenance.raw_sha256,'hex') AS source_raw_sha256,
                    encode(source_provenance.normalized_sha256,'hex') AS source_normalized_sha256
                FROM stockrescue.sales_history_observation o
                JOIN stockrescue.sales_history_revision origin
                    ON origin.org_id=o.org_id AND origin.observation_id=o.id AND origin.revision=1
                JOIN stockrescue.data_import_provenance source_provenance
                    ON source_provenance.org_id=origin.org_id AND source_provenance.source_identity_id=origin.source_identity_id
                        AND source_provenance.revision=origin.provenance_revision
                JOIN LATERAL (
                    SELECT revision,sold_quantity,in_stock_flag,source_reference,quality_flag,known_at,
                        supersedes_revision,corrected_by_user_id,correction_reason
                    FROM stockrescue.sales_history_revision r
                    WHERE r.org_id=o.org_id AND r.observation_id=o.id AND r.known_at<=:knownAt
                    ORDER BY r.revision DESC LIMIT 1
                ) r ON TRUE
                WHERE o.org_id=:org AND o.dataset_type=:kind AND o.store_id=:store
                    AND o.business_date BETWEEN :fromDate AND :toDate
                    AND (:afterDate IS NULL OR o.business_date<:afterDate OR (o.business_date=:afterDate AND o.id<:afterId))
                ORDER BY o.business_date DESC,o.id DESC LIMIT :limit
                """).param("org", organization).param("kind", kind.name()).param("store", store)
                .param("fromDate", from, Types.DATE).param("toDate", to, Types.DATE)
                .param("knownAt", asKnownAt.atOffset(java.time.ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("afterDate", afterDate, Types.DATE).param("afterId", afterId, Types.OTHER).param("limit", limit + 1)
                .query((row, index) -> observation(row)).list();
        return new Page(items, items.size() > limit);
    }

    private static SalesHistoryObservation observation(java.sql.ResultSet row) throws java.sql.SQLException {
        String dataset = row.getString("dataset_type");
        return new SalesHistoryObservation(row.getObject("id", UUID.class), row.getObject("org_id", UUID.class),
                ObservationKind.valueOf(dataset), row.getObject("store_id", UUID.class), row.getObject("product_id", UUID.class),
                row.getDate("business_date").toLocalDate(), row.getString("store_timezone"),
                row.getObject("source_id", UUID.class), row.getObject("source_identity_id", UUID.class),
                row.getInt("revision"), row.getObject("sold_quantity", Long.class), row.getObject("in_stock_flag", Boolean.class),
                row.getString("source_reference"), Quality.valueOf(row.getString("quality_flag")),
                row.getTimestamp("known_at").toInstant(), (Integer) row.getObject("supersedes_revision"),
                row.getObject("corrected_by_user_id", UUID.class), row.getString("correction_reason"),
                row.getInt("provenance_revision"), row.getObject("source_run_id", UUID.class),
                row.getObject("source_file_id", UUID.class), row.getObject("source_record_number", Integer.class),
                row.getObject("source_mapping_revision", Integer.class), row.getInt("source_schema_version"),
                row.getString("source_raw_sha256"), row.getString("source_normalized_sha256"));
    }

    public record Page(List<SalesHistoryObservation> items, boolean hasMore) { }
    public record ReferenceState(String timezone, boolean storeActive, long storeVersion,
            boolean productActive, long productVersion) { }
    private record StoreReference(String timezone, boolean active, long version) { }
    private record ProductReference(boolean active, long version) { }
    public record CorrectionReplay(UUID observationId, int revision, byte[] requestDigest) {
        public CorrectionReplay { requestDigest = requestDigest.clone(); }
        @Override public byte[] requestDigest() { return requestDigest.clone(); }
    }
}
