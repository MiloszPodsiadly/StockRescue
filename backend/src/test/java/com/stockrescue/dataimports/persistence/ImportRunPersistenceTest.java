package com.stockrescue.dataimports.persistence;

import java.util.UUID;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.stockrescue.dataimports.domain.ImportDataset;
import com.stockrescue.dataimports.domain.ImportRun;
import com.stockrescue.dataimports.domain.ImportRunConflict;
import com.stockrescue.dataimports.application.ImportRetentionService;
import com.stockrescue.support.InfrastructureTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class ImportRunPersistenceTest extends InfrastructureTestBase {
    private static final byte[] HASH = new byte[32];

    @Autowired private JdbcClient jdbc;
    @Autowired private ImportRunRepository runs;
    @Autowired private ImportRetentionRepository retention;
    @Autowired private ImportRetentionService retentionService;
    @Autowired private PlatformTransactionManager transactions;

    @Test
    void tenantQualifiedReadsAndOptimisticTransitionsRejectStaleUpdates() {
        var fixture = new Fixture();
        var run = ImportRun.uploaded(fixture.org, UUID.randomUUID(), fixture.source, null, ImportDataset.PRODUCTS);
        runs.create(run, fixture.actor, fixture.membership, fixture.audit("data-import-run", run.id(), "IMPORT_RUN_CREATED"));

        assertThat(runs.find(fixture.org, run.id())).contains(run);
        assertThat(runs.find(UUID.randomUUID(), run.id())).isEmpty();
        var scanned = run.scanned();
        runs.completeScan(scanned, run.version(), java.util.List.of("externalId"), ',', 1);
        assertThat(runs.find(fixture.org, run.id())).contains(scanned);
        assertThatThrownBy(() -> runs.transition(scanned, run.version()))
                .isInstanceOf(ImportRunConflict.class);
    }

    @Test
    void databaseRejectsSkippedLifecycleStagesAndCrossOrganizationSources() {
        var fixture = new Fixture();
        var run = ImportRun.uploaded(fixture.org, UUID.randomUUID(), fixture.source, null, ImportDataset.PRODUCTS);
        runs.create(run, fixture.actor, fixture.membership, fixture.audit("data-import-run", run.id(), "IMPORT_RUN_CREATED"));

        assertThatThrownBy(() -> jdbc.sql("UPDATE stockrescue.data_import_run SET status='VALIDATED',version=1 WHERE org_id=:org AND id=:id")
                .param("org", fixture.org).param("id", run.id()).update()).isInstanceOf(DataAccessException.class);
        var foreign = new Fixture();
        var crossOrganizationRun = ImportRun.uploaded(fixture.org, UUID.randomUUID(), foreign.source, null, ImportDataset.PRODUCTS);
        assertThatThrownBy(() -> runs.create(crossOrganizationRun, fixture.actor, fixture.membership,
                fixture.audit("data-import-run", crossOrganizationRun.id(), "IMPORT_RUN_CREATED")))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    @Transactional
    void sourceIdentityIsReservedInActivationAndCannotBeClaimedTwice() {
        var fixture = new Fixture();
        var prepared = prepareCommittingRun(fixture);
        claimSourceIdentity(fixture, prepared, UUID.randomUUID(), "PRODUCT-1");
        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO stockrescue.data_import_source_identity(id,org_id,source_id,dataset_type,external_id)
                VALUES (:id,:org,:source,'PRODUCTS','PRODUCT-1')
                """).param("id", UUID.randomUUID()).param("org", fixture.org).param("source", fixture.source).update())
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void concurrentSourceIdentityClaimsCommitOneProvenanceRevision() throws Exception {
        var fixture = new Fixture();
        var prepared = prepareCommittingRun(fixture);
        var start = new CountDownLatch(1);
        var ready = new CountDownLatch(2);
        var template = new TransactionTemplate(transactions);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> claimAfterBarrier(fixture, prepared, template, ready, start));
            var second = executor.submit(() -> claimAfterBarrier(fixture, prepared, template, ready, start));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(java.util.List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_source_identity WHERE org_id=:org AND external_id='PRODUCT-1'")
                .param("org", fixture.org).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_provenance WHERE org_id=:org AND run_id=:run")
                .param("org", fixture.org).param("run", prepared.run().id()).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void retentionSkipsLockedPayloadsThenPurgesExpiredTerminalRunWithoutChangingEvidence() throws Exception {
        var fixture = new Fixture();
        var terminalRun = ImportRun.uploaded(fixture.org, UUID.randomUUID(), fixture.source, null, ImportDataset.PRODUCTS);
        runs.create(terminalRun, fixture.actor, fixture.membership,
                fixture.audit("data-import-run", terminalRun.id(), "IMPORT_RUN_CREATED"));
        UUID terminalFile = insertExpiredFile(fixture, terminalRun);
        var scanned = terminalRun.scanned();
        runs.completeScan(scanned, terminalRun.version(), java.util.List.of("externalId"), ',', 1);
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_staging_row(org_id,run_id,file_id,record_number,raw_values,
                    raw_row_sha256,staged_at)
                VALUES (:org,:run,:file,1,CAST(:values AS jsonb),:hash,clock_timestamp()-INTERVAL '366 days')
                """).param("org", fixture.org).param("run", terminalRun.id()).param("file", terminalFile)
                .param("values", "{\"externalId\":\"PRODUCT-1\"}").param("hash", HASH).update();
        var aborted = scanned.abort();
        runs.transition(aborted, scanned.version());

        var activeRun = ImportRun.uploaded(fixture.org, UUID.randomUUID(), fixture.source, null, ImportDataset.PRODUCTS);
        runs.create(activeRun, fixture.actor, fixture.membership,
                fixture.audit("data-import-run", activeRun.id(), "IMPORT_RUN_CREATED"));
        UUID activeFile = insertExpiredFile(fixture, activeRun);

        Instant beforeTerminalRetention = Instant.now().minus(Duration.ofDays(1));
        retention.purgeExpiredFiles(beforeTerminalRetention, Instant.now(), 100);
        retention.purgeExpiredStaging(beforeTerminalRetention, Instant.now(), 500);
        assertThat(fileContentRetained(fixture.org, terminalRun.id())).isTrue();
        assertThat(stagingValuesRetained(fixture.org, terminalRun.id())).isTrue();

        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var template = new TransactionTemplate(transactions);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var holder = executor.submit(() -> template.executeWithoutResult(status -> {
                jdbc.sql("SELECT id FROM stockrescue.data_import_file WHERE org_id=:org AND run_id=:run FOR UPDATE")
                        .param("org", fixture.org).param("run", terminalRun.id()).query(UUID.class).single();
                jdbc.sql("SELECT record_number FROM stockrescue.data_import_staging_row WHERE org_id=:org AND run_id=:run FOR UPDATE")
                        .param("org", fixture.org).param("run", terminalRun.id()).query(Integer.class).single();
                locked.countDown();
                try {
                    if (!release.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("retention test lock timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("retention test lock interrupted", interrupted);
                }
            }));
            try {
                assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
                Instant eligibleAfterTerminal = Instant.now().plus(Duration.ofDays(366));
                retention.purgeExpiredFiles(eligibleAfterTerminal.minus(Duration.ofDays(90)), eligibleAfterTerminal, 100);
                retention.purgeExpiredStaging(eligibleAfterTerminal.minus(Duration.ofDays(365)), eligibleAfterTerminal, 500);
                assertThat(fileContentRetained(fixture.org, terminalRun.id())).isTrue();
                assertThat(stagingValuesRetained(fixture.org, terminalRun.id())).isTrue();
                assertThat(fileContentRetained(fixture.org, activeRun.id())).isTrue();
            } finally {
                release.countDown();
            }
            holder.get(20, TimeUnit.SECONDS);
        }

        Instant eligibleAfterTerminal = Instant.now().plus(Duration.ofDays(366));
        retention.purgeExpiredFiles(eligibleAfterTerminal.minus(Duration.ofDays(90)), eligibleAfterTerminal, 100);
        retention.purgeExpiredStaging(eligibleAfterTerminal.minus(Duration.ofDays(365)), eligibleAfterTerminal, 500);
        assertThat(fileContentRetained(fixture.org, terminalRun.id())).isFalse();
        assertThat(stagingValuesRetained(fixture.org, terminalRun.id())).isFalse();
        assertThat(fileContentRetained(fixture.org, activeRun.id())).isTrue();
        assertThat(jdbc.sql("SELECT raw_bytes FROM stockrescue.data_import_storage_usage WHERE org_id=:org")
                .param("org", fixture.org).query(Long.class).single()).isEqualTo(1L);
        assertThat(jdbc.sql("SELECT staged_bytes FROM stockrescue.data_import_storage_usage WHERE org_id=:org")
                .param("org", fixture.org).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT raw_sha256 FROM stockrescue.data_import_file WHERE org_id=:org AND id=:file")
                .param("org", fixture.org).param("file", terminalFile).query(byte[].class).single()).containsExactly(HASH);
        assertThat(jdbc.sql("SELECT raw_row_sha256 FROM stockrescue.data_import_staging_row WHERE org_id=:org AND run_id=:run")
                .param("org", fixture.org).param("run", terminalRun.id()).query(byte[].class).single()).containsExactly(HASH);
    }

    @Test
    void inactiveRunExpirySkipsConcurrentWorkAndWritesSystemAudit() throws Exception {
        var fixture = new Fixture();
        var run = ImportRun.uploaded(fixture.org, UUID.randomUUID(), fixture.source, null, ImportDataset.PRODUCTS);
        runs.create(run, fixture.actor, fixture.membership, fixture.audit("data-import-run", run.id(), "IMPORT_RUN_CREATED"));
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var template = new TransactionTemplate(transactions);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var holder = executor.submit(() -> template.executeWithoutResult(status -> {
                jdbc.sql("SELECT id FROM stockrescue.data_import_run WHERE org_id=:org AND id=:run FOR UPDATE")
                        .param("org", fixture.org).param("run", run.id()).query(UUID.class).single();
                locked.countDown();
                try {
                    if (!release.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("retention test lock timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("retention test lock interrupted", interrupted);
                }
            }));
            try {
                assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
                Instant simulatedIdleRun = Instant.now().plus(Duration.ofDays(31));
                retentionService.runCycle(simulatedIdleRun);
                assertThat(runStatus(fixture.org, run.id())).isEqualTo("UPLOADED");
            } finally {
                release.countDown();
            }
            holder.get(20, TimeUnit.SECONDS);
        }

        assertThat(retentionService.runCycle(Instant.now().plus(Duration.ofDays(31)))).isEqualTo(1);
        assertThat(runStatus(fixture.org, run.id())).isEqualTo("ABORTED");
        assertThat(jdbc.sql("SELECT failure_code FROM stockrescue.data_import_run WHERE org_id=:org AND id=:run")
                .param("org", fixture.org).param("run", run.id()).query(String.class).single()).isEqualTo("IMPORT_RUN_EXPIRED");
        assertThat(jdbc.sql("""
                SELECT actor_type,actor_user_id IS NULL FROM stockrescue.audit_entry
                WHERE org_id=:org AND resource_id=:run AND action='IMPORT_RUN_EXPIRED'
                """).param("org", fixture.org).param("run", run.id()).query((row, index) ->
                        java.util.List.of(row.getString(1), row.getBoolean(2))).single())
                .containsExactly("SYSTEM", true);
        assertThatThrownBy(() -> runs.transition(run.scanned(), run.version())).isInstanceOf(ImportRunConflict.class);
    }

    @Test
    void boundedRetentionDrainsOneHundredThousandStagingRowsAndReleasesQuota() {
        var fixture = new Fixture();
        var run = ImportRun.uploaded(fixture.org, UUID.randomUUID(), fixture.source, null, ImportDataset.PRODUCTS);
        runs.create(run, fixture.actor, fixture.membership, fixture.audit("data-import-run", run.id(), "IMPORT_RUN_CREATED"));
        UUID file = insertExpiredFile(fixture, run);
        var scanned = run.scanned();
        runs.completeScan(scanned, run.version(), java.util.List.of("externalId"), ',', 100_000);
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_staging_row(org_id,run_id,file_id,record_number,raw_values,
                    raw_row_sha256,staged_at)
                SELECT :org,:run,:file,n,jsonb_build_object('externalId',n::text),:hash,
                    clock_timestamp()-INTERVAL '366 days'
                FROM generate_series(1,100000) AS n
                """).param("org", fixture.org).param("run", run.id()).param("file", file).param("hash", HASH).update();
        runs.transition(scanned.abort(), scanned.version());

        Instant simulatedRetentionDate = Instant.now().plus(Duration.ofDays(366));
        long startedAt = System.nanoTime();
        int cycles = 0;
        while (stagedRawValueCount(fixture.org, run.id()) > 0 && cycles < 6) {
            retentionService.runCycle(simulatedRetentionDate);
            cycles++;
        }
        long drainSeconds = Duration.ofNanos(System.nanoTime() - startedAt).toSeconds();

        assertThat(stagedRawValueCount(fixture.org, run.id())).isZero();
        assertThat(cycles).isLessThanOrEqualTo(5);
        assertThat(drainSeconds).isLessThan(120);
        assertThat(jdbc.sql("SELECT staged_bytes FROM stockrescue.data_import_storage_usage WHERE org_id=:org")
                .param("org", fixture.org).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT raw_bytes FROM stockrescue.data_import_storage_usage WHERE org_id=:org")
                .param("org", fixture.org).query(Long.class).single()).isZero();

        var replacement = ImportRun.uploaded(fixture.org, UUID.randomUUID(), fixture.source, null, ImportDataset.PRODUCTS);
        runs.create(replacement, fixture.actor, fixture.membership,
                fixture.audit("data-import-run", replacement.id(), "IMPORT_RUN_CREATED"));
        UUID replacementFile = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_file(id,org_id,run_id,original_filename,media_type,
                    byte_size,raw_sha256,content)
                VALUES (:id,:org,:run,'replacement.csv','text/csv',1,:hash,:content)
                """).param("id", replacementFile).param("org", fixture.org).param("run", replacement.id())
                .param("hash", HASH).param("content", new byte[] {1}).update();
        var replacementScanned = replacement.scanned();
        runs.completeScan(replacementScanned, replacement.version(), java.util.List.of("externalId"), ',', 1);
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_staging_row(org_id,run_id,file_id,record_number,raw_values,raw_row_sha256)
                VALUES (:org,:run,:file,1,CAST(:values AS jsonb),:hash)
                """).param("org", fixture.org).param("run", replacement.id()).param("file", replacementFile)
                .param("values", "{\"externalId\":\"REPLACEMENT\"}").param("hash", HASH).update();
        assertThat(stagedRawValueCount(fixture.org, replacement.id())).isEqualTo(1);
        assertThat(jdbc.sql("SELECT raw_bytes>0 AND staged_bytes>0 FROM stockrescue.data_import_storage_usage WHERE org_id=:org")
                .param("org", fixture.org).query(Boolean.class).single()).isTrue();
    }

    private long stagedRawValueCount(UUID organization, UUID run) {
        return jdbc.sql("SELECT count(*) FROM stockrescue.data_import_staging_row WHERE org_id=:org AND run_id=:run AND raw_values IS NOT NULL")
                .param("org", organization).param("run", run).query(Long.class).single();
    }

    private String runStatus(UUID organization, UUID run) {
        return jdbc.sql("SELECT status FROM stockrescue.data_import_run WHERE org_id=:org AND id=:run")
                .param("org", organization).param("run", run).query(String.class).single();
    }

    private UUID insertExpiredFile(Fixture fixture, ImportRun run) {
        UUID file = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_file(id,org_id,run_id,original_filename,media_type,byte_size,
                    raw_sha256,content,uploaded_at)
                VALUES (:id,:org,:run,'products.csv','text/csv',1,:hash,:content,clock_timestamp()-INTERVAL '91 days')
                """).param("id", file).param("org", fixture.org).param("run", run.id()).param("hash", HASH)
                .param("content", new byte[] {1}).update();
        return file;
    }

    private boolean fileContentRetained(UUID organization, UUID run) {
        return jdbc.sql("SELECT content IS NOT NULL FROM stockrescue.data_import_file WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", run).query(Boolean.class).single();
    }

    private boolean stagingValuesRetained(UUID organization, UUID run) {
        return jdbc.sql("SELECT raw_values IS NOT NULL FROM stockrescue.data_import_staging_row WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", run).query(Boolean.class).single();
    }

    private boolean claimAfterBarrier(Fixture fixture, PreparedImport prepared, TransactionTemplate template,
            CountDownLatch ready, CountDownLatch start) throws InterruptedException {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) return false;
        try {
            return Boolean.TRUE.equals(template.execute(transaction -> {
                claimSourceIdentity(fixture, prepared, UUID.randomUUID(), "PRODUCT-1");
                return true;
            }));
        } catch (DataAccessException duplicateIdentity) {
            return false;
        }
    }

    private PreparedImport prepareCommittingRun(Fixture fixture) {
        var run = ImportRun.uploaded(fixture.org, UUID.randomUUID(), fixture.source, null, ImportDataset.PRODUCTS);
        runs.create(run, fixture.actor, fixture.membership, fixture.audit("data-import-run", run.id(), "IMPORT_RUN_CREATED"));
        var file = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_file(id,org_id,run_id,original_filename,media_type,byte_size,raw_sha256,content)
                VALUES (:id,:org,:run,'products.csv','text/csv',1,:hash,:content)
                """).param("id", file).param("org", fixture.org).param("run", run.id()).param("hash", HASH)
                .param("content", new byte[] {1}).update();
        var scanned = run.scanned();
        runs.completeScan(scanned, run.version(), java.util.List.of("externalId"), ',', 1);
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_staging_row(org_id,run_id,file_id,record_number,raw_values,raw_row_sha256)
                VALUES (:org,:run,:file,1,CAST(:values AS jsonb),:hash)
                """).param("org", fixture.org).param("run", run.id()).param("file", file)
                .param("values", "{\"externalId\":\"PRODUCT-1\"}").param("hash", HASH).update();
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_mapping_revision(org_id,run_id,revision,schema_version,mapping,
                    mapping_sha256,audit_entry_id,created_by_membership_id,created_by_user_id)
                VALUES (:org,:run,1,1,CAST(:mapping AS jsonb),:hash,:audit,:membership,:actor)
                """).param("org", fixture.org).param("run", run.id()).param("mapping", "{\"externalId\":0}")
                .param("hash", HASH).param("audit", fixture.audit("data-import-mapping", run.id(), "IMPORT_MAPPING_REVISED"))
                .param("membership", fixture.membership).param("actor", fixture.actor).update();
        var mapped = scanned.mapped(1);
        runs.transition(mapped, scanned.version());
        var validating = mapped.validating();
        runs.transition(validating, mapped.version());
        var validated = validating.validationCompleted(false);
        runs.transition(validated, validating.version());
        UUID previewId = UUID.randomUUID();
        UUID previewAudit = fixture.audit("data-import-preview", run.id(), "IMPORT_PREVIEW_CREATED");
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_preview_manifest(id,org_id,run_id,mapping_revision,
                    validation_revision,schema_version,preview_digest,normalized_sha256,manifest,record_count,
                    create_count,reuse_count,warning_count,blocking_count,created_by_membership_id,
                    created_by_user_id,audit_entry_id)
                VALUES (:id,:org,:run,1,1,1,:digest,:normalized,CAST(:manifest AS jsonb),1,1,0,0,0,
                    :membership,:actor,:audit)
                """).param("id", previewId).param("org", fixture.org).param("run", run.id())
                .param("digest", HASH).param("normalized", HASH).param("manifest", "{}")
                .param("membership", fixture.membership).param("actor", fixture.actor).param("audit", previewAudit).update();
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_preview_row(org_id,run_id,preview_id,preview_digest,
                    mapping_revision,validation_revision,file_id,scan_generation,record_number,canonical_sha256,
                    logical_identity_sha256,plan_action,resolution)
                VALUES (:org,:run,:preview,:digest,1,1,:file,1,1,:canonical,:identity,'CREATE',CAST('{}' AS jsonb))
                """).param("org", fixture.org).param("run", run.id()).param("preview", previewId)
                .param("digest", HASH).param("file", file).param("canonical", HASH).param("identity", HASH).update();
        var previewed = validated.previewed(HASH);
        runs.transition(previewed, validated.version());
        UUID confirmationAudit = fixture.audit("data-import-preview", run.id(), "IMPORT_PREVIEW_CONFIRMED");
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_preview_confirmation(org_id,run_id,preview_id,preview_digest,
                    mapping_revision,acknowledged_warnings,confirmed_by_membership_id,confirmed_by_user_id,audit_entry_id)
                VALUES (:org,:run,:preview,:digest,1,false,:membership,:actor,:audit)
                """).param("org", fixture.org).param("run", run.id()).param("preview", previewId)
                .param("digest", HASH).param("membership", fixture.membership).param("actor", fixture.actor)
                .param("audit", confirmationAudit).update();
        var ready = previewed.readyToCommit(HASH);
        runs.transition(ready, previewed.version());
        var committing = ready.committing(HASH);
        runs.transition(committing, ready.version());
        return new PreparedImport(run, file);
    }

    private void claimSourceIdentity(Fixture fixture, PreparedImport prepared, UUID identity, String externalId) {
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_source_identity(id,org_id,source_id,dataset_type,external_id)
                VALUES (:id,:org,:source,'PRODUCTS',:externalId)
                """).param("id", identity).param("org", fixture.org).param("source", fixture.source)
                .param("externalId", externalId).update();
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_provenance(org_id,source_identity_id,source_id,dataset_type,revision,
                    run_id,file_id,scan_generation,record_number,mapping_revision,schema_version,raw_sha256,normalized_sha256)
                VALUES (:org,:identity,:source,'PRODUCTS',1,:run,:file,1,1,1,1,:hash,:hash)
                """).param("org", fixture.org).param("identity", identity).param("source", fixture.source)
                .param("run", prepared.run().id()).param("file", prepared.file()).param("hash", HASH).update();
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_identity_binding(org_id,source_identity_id,entity_type,product_id)
                VALUES (:org,:identity,'PRODUCT',:product)
                """).param("org", fixture.org).param("identity", identity).param("product", fixture.product).update();
    }

    private record PreparedImport(ImportRun run, UUID file) { }

    private final class Fixture {
        private final UUID org = UUID.randomUUID();
        private final UUID actor = UUID.randomUUID();
        private final UUID membership = UUID.randomUUID();
        private final UUID source = UUID.randomUUID();
        private final UUID product = UUID.randomUUID();

        private Fixture() {
            jdbc.sql("INSERT INTO stockrescue.user_account(id,email_display) VALUES (:id,:email)")
                    .param("id", actor).param("email", "import-" + actor + "@example.test").update();
            jdbc.sql("INSERT INTO stockrescue.organization(id,name,created_by_user_id) VALUES (:id,:name,:actor)")
                    .param("id", org).param("name", "Import test " + org).param("actor", actor).update();
            jdbc.sql("INSERT INTO stockrescue.membership(id,org_id,user_id,org_role) VALUES (:id,:org,:actor,'ORG_ADMIN')")
                    .param("id", membership).param("org", org).param("actor", actor).update();
            jdbc.sql("""
                    INSERT INTO stockrescue.product(id,org_id,sku,name,base_unit,category,temperature_class)
                    VALUES (:id,:org,'IMPORT-IDENTITY','Synthetic product','EA','UNCLASSIFIED','AMBIENT')
                    """).param("id", product).param("org", org).update();
            UUID sourceAudit = audit("data-import-source", source, "IMPORT_SOURCE_REGISTERED");
            jdbc.sql("""
                    INSERT INTO stockrescue.data_import_source(id,org_id,source_key,source_kind,display_name,
                        audit_entry_id,created_by_membership_id,created_by_user_id)
                    VALUES (:id,:org,:key,'SPREADSHEET','Synthetic import fixture',:audit,:membership,:actor)
                    """).param("id", source).param("org", org).param("key", "fixture-" + source).param("audit", sourceAudit)
                    .param("membership", membership).param("actor", actor).update();
        }

        private UUID audit(String resourceType, UUID resourceId, String action) {
            UUID auditId = UUID.randomUUID();
            jdbc.sql("""
                    INSERT INTO stockrescue.audit_entry(id,actor_user_id,org_id,resource_type,resource_id,action,correlation_id)
                    VALUES (:id,:actor,:org,:type,:resource,:action,'import-test')
                    """).param("id", auditId).param("actor", actor).param("org", org).param("type", resourceType)
                    .param("resource", resourceId).param("action", action).update();
            return auditId;
        }
    }
}
