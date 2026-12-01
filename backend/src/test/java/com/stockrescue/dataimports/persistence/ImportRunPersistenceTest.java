package com.stockrescue.dataimports.persistence;

import java.util.UUID;
import java.time.Duration;
import java.time.Instant;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.stockrescue.dataimports.domain.ImportDataset;
import com.stockrescue.dataimports.domain.ImportRun;
import com.stockrescue.dataimports.domain.ImportRunConflict;
import com.stockrescue.dataimports.application.ImportRetentionService;
import com.stockrescue.dataimports.persistence.ImportRetentionRepository.PreviewPayloadCandidate;
import com.stockrescue.dataimports.persistence.ImportRetentionRepository.PreviewPayloadKey;
import com.stockrescue.platform.audit.AuditWriter;
import com.stockrescue.support.InfrastructureTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest
class ImportRunPersistenceTest extends InfrastructureTestBase {
    private static final byte[] HASH = new byte[32];

    @Autowired private JdbcClient jdbc;
    @Autowired private ImportRunRepository runs;
    @MockitoSpyBean private ImportRetentionRepository retention;
    @Autowired private ImportRetentionService retentionService;
    @Autowired private AuditWriter audit;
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
    void boundedRetentionDrainsOneHundredThousandStagingRowsAndReleasesQuota() throws Exception {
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
        ageRun(fixture.org, run.id(), Instant.now().minus(Duration.ofDays(366)));

        Instant retentionNow = Instant.now();
        long startedAt = System.nanoTime();
        int cycles = 0;
        while (stagedRawValueCount(fixture.org, run.id()) > 0 && cycles < 6) {
            retentionService.runCycle(retentionNow);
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

    @Test
    void terminalPreviewCompactionReleasesOnlyPayloadAndPreservesVerifiableProof() throws Exception {
        var fixture = new Fixture();
        var ready = prepareReadyRun(fixture, true);
        UUID runId = ready.run().id();
        UUID previewId = jdbc.sql("SELECT id FROM stockrescue.data_import_preview_manifest WHERE org_id=:org AND run_id=:run")
                .param("org", fixture.org).param("run", runId).query(UUID.class).single();
        assertThatThrownBy(() -> jdbc.sql("UPDATE stockrescue.data_import_preview_row SET resolution=NULL "
                + "WHERE org_id=:org AND run_id=:run")
                .param("org", fixture.org).param("run", runId).update()).isInstanceOf(DataAccessException.class);

        var committing = prepareCommittingRun(new Fixture());
        var recoverableReady = prepareReadyRun(new Fixture());
        runs.transition(recoverableReady.run().recoverableFailure(), recoverableReady.run().version());
        assertThat(previewPayloadRetained(committing.run().organizationId(), committing.run().id())).isTrue();
        assertThat(previewPayloadRetained(recoverableReady.run().organizationId(), recoverableReady.run().id())).isTrue();

        runs.transition(ready.run().abort(), ready.run().version());
        Instant agedAt = Instant.now().minus(Duration.ofDays(366));
        ageRun(fixture.org, runId, agedAt);
        long payloadBytes = jdbc.sql("SELECT sum(octet_length(resolution::text)) FROM stockrescue.data_import_preview_row "
                + "WHERE org_id=:org AND run_id=:run")
                .param("org", fixture.org).param("run", runId).query(Long.class).single();
        long evidenceUsage = storageUsage(fixture.org, "evidence_bytes");
        assertThat(storageUsage(fixture.org, "preview_bytes")).isEqualTo(payloadBytes).isPositive();
        assertThat(evidenceUsage).isPositive();

        Instant eligibleAt = agedAt.plus(Duration.ofDays(365));
        assertThatThrownBy(() -> jdbc.sql("UPDATE stockrescue.data_import_preview_row SET resolution=NULL "
                + "WHERE org_id=:org AND run_id=:run")
                .param("org", fixture.org).param("run", runId).update())
                .isInstanceOf(DataAccessException.class);
        assertThat(previewPayloadRetained(fixture.org, runId)).isTrue();
        assertThat(storageUsage(fixture.org, "preview_bytes")).isEqualTo(payloadBytes);

        retentionService.runCycle(eligibleAt.minusMillis(1));
        assertThat(previewPayloadRetained(fixture.org, runId)).isTrue();
        var start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> {
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("parallel purge start timed out");
                return retentionService.runCycle(eligibleAt);
            });
            var second = executor.submit(() -> {
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("parallel purge start timed out");
                return retentionService.runCycle(eligibleAt);
            });
            start.countDown();
            assertThat(first.get(30, TimeUnit.SECONDS) + second.get(30, TimeUnit.SECONDS)).isGreaterThanOrEqualTo(1);
        }
        assertThat(previewPayloadRetained(fixture.org, runId)).isFalse();
        assertThat(previewRowCount(fixture.org, runId)).isEqualTo(1);
        assertThat(storageUsage(fixture.org, "preview_bytes")).isZero();
        assertThat(storageUsage(fixture.org, "evidence_bytes")).isEqualTo(evidenceUsage);

        var proof = jdbc.sql("SELECT canonical_sha256,logical_identity_sha256,resolution_sha256,plan_action "
                + "FROM stockrescue.data_import_preview_row WHERE org_id=:org AND run_id=:run AND preview_id=:preview")
                .param("org", fixture.org).param("run", runId).param("preview", previewId)
                .query((row, index) -> java.util.List.of(hex(row.getBytes("canonical_sha256")),
                        hex(row.getBytes("logical_identity_sha256")), hex(row.getBytes("resolution_sha256")),
                        row.getString("plan_action"))).single();
        assertThat(proof.get(0)).isEqualTo(hex(HASH));
        assertThat(proof.get(1)).isEqualTo(hex(HASH));
        assertThat(proof.get(3)).isEqualTo("CREATE");
        byte[] retainedProofDigest = framedSha256(proof.get(0) + ":CREATE:" + proof.get(2));
        assertThat(jdbc.sql("SELECT manifest->>'resolutionEvidenceSha256' FROM stockrescue.data_import_preview_manifest "
                + "WHERE org_id=:org AND run_id=:run AND id=:preview")
                .param("org", fixture.org).param("run", runId).param("preview", previewId).query(String.class).single())
                .isEqualTo(hex(retainedProofDigest));
        assertThatThrownBy(() -> jdbc.sql("UPDATE stockrescue.data_import_preview_row SET resolution_sha256=:hash "
                + "WHERE org_id=:org AND run_id=:run")
                .param("hash", new byte[32]).param("org", fixture.org).param("run", runId).update())
                .isInstanceOf(DataAccessException.class);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org "
                + "AND resource_type='data-import-preview-retention' AND action='IMPORT_PREVIEW_PAYLOAD_PURGED' "
                + "AND changes->>'rows'='1' AND changes->>'payloadBytes'=:bytes")
                .param("org", fixture.org).param("bytes", Long.toString(payloadBytes)).query(Long.class).single()).isEqualTo(1);
        long purgeReceipts = jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org "
                + "AND resource_type='data-import-preview-retention' AND action='IMPORT_PREVIEW_PAYLOAD_PURGED'")
                .param("org", fixture.org).query(Long.class).single();
        assertThat(purgeReceipts).isEqualTo(1);
        retentionService.runCycle(eligibleAt.plusSeconds(1));
        assertThat(storageUsage(fixture.org, "preview_bytes")).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org "
                + "AND resource_type='data-import-preview-retention' AND action='IMPORT_PREVIEW_PAYLOAD_PURGED'")
                .param("org", fixture.org).query(Long.class).single()).isEqualTo(purgeReceipts);

        var replacement = prepareReadyRun(fixture);
        assertThat(replacement.run().status().name()).isEqualTo("READY_TO_COMMIT");
        assertThat(storageUsage(fixture.org, "preview_bytes")).isPositive();
    }

    @Test
    void previewPayloadPurgeRollsBackWhenItsAuditReceiptFails() throws Exception {
        var fixture = new Fixture();
        var ready = prepareReadyRun(fixture);
        runs.transition(ready.run().abort(), ready.run().version());
        Instant agedAt = Instant.now().minus(Duration.ofDays(366));
        ageRun(fixture.org, ready.run().id(), agedAt);
        long payloadBytes = storageUsage(fixture.org, "preview_bytes");
        Instant eligibleAt = agedAt.plus(Duration.ofDays(365));
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String functionName = "test_reject_preview_purge_" + suffix;
        String triggerName = "test_reject_preview_purge_" + suffix;
        try (var connection = java.sql.DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword()); var statement = connection.createStatement()) {
            statement.execute("CREATE FUNCTION stockrescue." + functionName + "() RETURNS trigger "
                    + "LANGUAGE plpgsql SET search_path=pg_catalog AS $$ BEGIN "
                    + "IF NEW.action='IMPORT_PREVIEW_PAYLOAD_PURGED' THEN "
                    + "RAISE EXCEPTION 'injected preview purge audit failure' USING ERRCODE='23514'; "
                    + "END IF; RETURN NEW; END $$");
            statement.execute("CREATE TRIGGER " + triggerName
                    + " BEFORE INSERT ON stockrescue.audit_entry FOR EACH ROW "
                    + "EXECUTE FUNCTION stockrescue." + functionName + "()");
        }
        try {
            assertThatThrownBy(() -> retentionService.runCycle(eligibleAt)).isInstanceOf(RuntimeException.class);
        } finally {
            try (var connection = java.sql.DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                    POSTGRES.getUsername(), POSTGRES.getPassword()); var statement = connection.createStatement()) {
                statement.execute("DROP TRIGGER IF EXISTS " + triggerName + " ON stockrescue.audit_entry");
                statement.execute("DROP FUNCTION IF EXISTS stockrescue." + functionName + "()");
            }
        }
        assertThat(previewPayloadRetained(fixture.org, ready.run().id())).isTrue();
        assertThat(storageUsage(fixture.org, "preview_bytes")).isEqualTo(payloadBytes);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org "
                + "AND resource_type='data-import-preview-retention' AND action='IMPORT_PREVIEW_PAYLOAD_PURGED'")
                .param("org", fixture.org).query(Long.class).single()).isZero();

        retentionService.runCycle(eligibleAt);
        assertThat(previewPayloadRetained(fixture.org, ready.run().id())).isFalse();
        assertThat(storageUsage(fixture.org, "preview_bytes")).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org "
                + "AND resource_type='data-import-preview-retention' AND action='IMPORT_PREVIEW_PAYLOAD_PURGED'")
                .param("org", fixture.org).query(Long.class).single()).isEqualTo(1);
        retentionService.runCycle(eligibleAt.plusSeconds(1));
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org "
                + "AND resource_type='data-import-preview-retention' AND action='IMPORT_PREVIEW_PAYLOAD_PURGED'")
                .param("org", fixture.org).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void previewPayloadPurgeRollsBackWhenUpdatedKeysDifferFromLockedKeys() throws Exception {
        var fixture = new Fixture();
        var ready = prepareReadyRun(fixture);
        runs.transition(ready.run().abort(), ready.run().version());
        Instant agedAt = Instant.now().minus(Duration.ofDays(366));
        ageRun(fixture.org, ready.run().id(), agedAt);
        long payloadBytes = storageUsage(fixture.org, "preview_bytes");
        Instant eligibleAt = agedAt.plus(Duration.ofDays(365));

        doAnswer(invocation -> {
            invocation.callRealMethod();
            return List.of();
        }).when(retention).purgeExpiredPreviewPayload(anyList(), any(Instant.class));

        assertThatThrownBy(() -> retentionService.runCycle(eligibleAt))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Locked preview retention keys or payload accounting changed");
        assertThat(previewPayloadRetained(fixture.org, ready.run().id())).isTrue();
        assertThat(storageUsage(fixture.org, "preview_bytes")).isEqualTo(payloadBytes);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org "
                + "AND resource_type='data-import-preview-retention' AND action='IMPORT_PREVIEW_PAYLOAD_PURGED'")
                .param("org", fixture.org).query(Long.class).single()).isZero();
    }

    @Test
    void emptyAndOversizedPreviewRetentionBatchesDoNotIssueUnboundedUpdatesOrAudit() {
        var fixture = new Fixture();
        long before = storageUsage(fixture.org, "preview_bytes");
        retentionService.runCycle(Instant.parse("1800-01-01T00:00:00Z"));
        assertThat(storageUsage(fixture.org, "preview_bytes")).isEqualTo(before);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org "
                + "AND resource_type='data-import-preview-retention' AND action='IMPORT_PREVIEW_PAYLOAD_PURGED'")
                .param("org", fixture.org).query(Long.class).single()).isZero();

        var candidate = new PreviewPayloadCandidate(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1, 2);
        var oversized = Collections.nCopies(5_001, candidate);
        assertThatThrownBy(() -> retention.purgeExpiredPreviewPayload(oversized, Instant.now()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Preview retention candidate batch exceeds its bound");
    }

    @Test
    void previewRetentionPurgesTheExactLockedBatchWhenSkippedOlderRunBecomesAvailable() throws Exception {
        var fixture = new Fixture();
        var older = prepareReadyRun(fixture);
        runs.transition(older.run().abort(), older.run().version());
        var selected = prepareReadyRun(fixture);
        runs.transition(selected.run().abort(), selected.run().version());
        var otherTenant = new Fixture();
        var unselected = prepareReadyRun(otherTenant);
        runs.transition(unselected.run().abort(), unselected.run().version());
        UUID selectedPreview = selectedPreviewId(fixture.org, selected.run().id());

        Instant oldest = Instant.parse("2000-01-01T00:00:00Z");
        ageRun(fixture.org, older.run().id(), oldest);
        ageRun(fixture.org, selected.run().id(), oldest.plusSeconds(1));
        ageRun(otherTenant.org, unselected.run().id(), oldest.plusSeconds(2));
        Instant eligibleAt = Instant.parse("2001-01-10T00:00:00Z");
        Instant terminalBefore = eligibleAt.minus(Duration.ofDays(365));
        long tenantUsageBefore = storageUsage(fixture.org, "preview_bytes");
        long otherTenantUsageBefore = storageUsage(otherTenant.org, "preview_bytes");
        var olderLocked = new CountDownLatch(1);
        var releaseOlder = new CountDownLatch(1);
        var selectedBatchReady = new CountDownLatch(1);
        var continuePurge = new CountDownLatch(1);
        var selectedCandidates = new AtomicReference<List<PreviewPayloadCandidate>>();
        var transaction = new TransactionTemplate(transactions);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var holder = executor.submit(() -> transaction.executeWithoutResult(status -> {
                jdbc.sql("SELECT id FROM stockrescue.data_import_run WHERE org_id=:org AND id=:run FOR UPDATE")
                        .param("org", fixture.org).param("run", older.run().id()).query(UUID.class).single();
                olderLocked.countDown();
                awaitLatch(releaseOlder, "older preview row lock release");
            }));
            assertThat(olderLocked.await(10, TimeUnit.SECONDS)).isTrue();

            var purge = executor.submit(() -> transaction.execute(status -> {
                var candidates = retention.lockExpiredPreviewPayload(terminalBefore, 1);
                selectedCandidates.set(List.copyOf(candidates));
                selectedBatchReady.countDown();
                awaitLatch(continuePurge, "preview retention purge release");
                long payloadBytes = candidates.stream().mapToLong(PreviewPayloadCandidate::payloadBytes).sum();
                audit.systemSecurityChangeWithId(fixture.org, "data-import-preview-retention", fixture.org,
                        "IMPORT_PREVIEW_PAYLOAD_PURGED",
                        java.util.Map.of("rows", candidates.size(), "payloadBytes", payloadBytes),
                        "Aged terminal preview resolution payload was compacted; immutable proof was retained");
                var purged = retention.purgeExpiredPreviewPayload(candidates, terminalBefore);
                return new PreviewPurgeAttempt(candidates, purged);
            }));

            assertThat(selectedBatchReady.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(selectedCandidates.get()).extracting(PreviewPayloadCandidate::key)
                    .containsExactly(new PreviewPayloadKey(fixture.org, selected.run().id(),
                            selectedPreview, 1));

            releaseOlder.countDown();
            holder.get(10, TimeUnit.SECONDS);
            continuePurge.countDown();
            var result = purge.get(30, TimeUnit.SECONDS);
            assertThat(result.purged()).isEqualTo(result.selected());
            assertThat(result.purged()).extracting(PreviewPayloadCandidate::runId)
                    .containsExactly(selected.run().id());
        } finally {
            releaseOlder.countDown();
            continuePurge.countDown();
        }

        long selectedBytes = selectedCandidates.get().get(0).payloadBytes();
        assertThat(previewPayloadRetained(fixture.org, selected.run().id())).isFalse();
        assertThat(previewPayloadRetained(fixture.org, older.run().id())).isTrue();
        assertThat(previewPayloadRetained(otherTenant.org, unselected.run().id())).isTrue();
        assertThat(storageUsage(fixture.org, "preview_bytes")).isEqualTo(tenantUsageBefore - selectedBytes);
        assertThat(storageUsage(otherTenant.org, "preview_bytes")).isEqualTo(otherTenantUsageBefore);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org "
                + "AND resource_type='data-import-preview-retention' AND action='IMPORT_PREVIEW_PAYLOAD_PURGED' "
                + "AND changes->>'rows'='1' AND changes->>'payloadBytes'=:bytes")
                .param("org", fixture.org).param("bytes", Long.toString(selectedBytes)).query(Long.class).single())
                .isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org "
                + "AND resource_type='data-import-preview-retention' AND action='IMPORT_PREVIEW_PAYLOAD_PURGED'")
                .param("org", otherTenant.org).query(Long.class).single()).isZero();

        retentionService.runCycle(eligibleAt);
        assertThat(previewPayloadRetained(fixture.org, older.run().id())).isFalse();
        assertThat(previewPayloadRetained(otherTenant.org, unselected.run().id())).isFalse();
    }

    @Test
    void concurrentActivationStartDoesNotLoseItsCurrentPreviewToRetention() throws Exception {
        var fixture = new Fixture();
        var ready = prepareReadyRun(fixture);
        Instant agedAt = Instant.now().minus(Duration.ofDays(366));
        ageRun(fixture.org, ready.run().id(), agedAt);
        Instant cutoff = agedAt.plus(Duration.ofDays(365));
        long payloadBytes = storageUsage(fixture.org, "preview_bytes");
        var start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var activationStart = executor.submit(() -> {
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("activation start timed out");
                runs.transition(ready.run().committing(HASH), ready.run().version());
                return true;
            });
            var compaction = executor.submit(() -> {
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("retention start timed out");
                return retention.lockExpiredPreviewPayload(cutoff, 5_000).stream()
                        .noneMatch(candidate -> candidate.runId().equals(ready.run().id()));
            });
            start.countDown();
            assertThat(activationStart.get(30, TimeUnit.SECONDS)).isTrue();
            assertThat(compaction.get(30, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(runStatus(fixture.org, ready.run().id())).isEqualTo("COMMITTING");
        assertThat(previewPayloadRetained(fixture.org, ready.run().id())).isTrue();
        assertThat(storageUsage(fixture.org, "preview_bytes")).isEqualTo(payloadBytes);
    }

    private long stagedRawValueCount(UUID organization, UUID run) {
        return jdbc.sql("SELECT count(*) FROM stockrescue.data_import_staging_row WHERE org_id=:org AND run_id=:run AND raw_values IS NOT NULL")
                .param("org", organization).param("run", run).query(Long.class).single();
    }

    private String runStatus(UUID organization, UUID run) {
        return jdbc.sql("SELECT status FROM stockrescue.data_import_run WHERE org_id=:org AND id=:run")
                .param("org", organization).param("run", run).query(String.class).single();
    }

    private UUID selectedPreviewId(UUID organization, UUID run) {
        return jdbc.sql("SELECT id FROM stockrescue.data_import_preview_manifest WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", run).query(UUID.class).single();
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
        var ready = prepareReadyRun(fixture);
        var committing = ready.run().committing(HASH);
        runs.transition(committing, ready.run().version());
        return new PreparedImport(committing, ready.file());
    }

    private PreparedImport prepareReadyRun(Fixture fixture) { return prepareReadyRun(fixture, false); }

    private PreparedImport prepareReadyRun(Fixture fixture, boolean rejectMismatchedResolutionDigest) {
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
        byte[] resolutionHash = sha256("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String resolutionEvidenceHash = hex(framedSha256(hex(HASH) + ":CREATE:" + hex(resolutionHash)));
        String manifestJson = "{\"resolutionEvidenceSha256\":\"" + resolutionEvidenceHash + "\"}";
        UUID previewAudit = fixture.audit("data-import-preview", run.id(), "IMPORT_PREVIEW_CREATED");
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_preview_manifest(id,org_id,run_id,mapping_revision,
                    validation_revision,schema_version,preview_digest,normalized_sha256,manifest,record_count,
                    create_count,reuse_count,warning_count,blocking_count,created_by_membership_id,
                    created_by_user_id,audit_entry_id)
                VALUES (:id,:org,:run,1,1,1,:digest,:normalized,CAST(:manifest AS jsonb),1,1,0,0,0,
                    :membership,:actor,:audit)
                """).param("id", previewId).param("org", fixture.org).param("run", run.id())
                .param("digest", HASH).param("normalized", HASH).param("manifest", manifestJson)
                .param("membership", fixture.membership).param("actor", fixture.actor).param("audit", previewAudit).update();
        if (rejectMismatchedResolutionDigest) {
            assertThatThrownBy(() -> jdbc.sql("""
                    INSERT INTO stockrescue.data_import_preview_row(org_id,run_id,preview_id,preview_digest,
                        mapping_revision,validation_revision,file_id,scan_generation,record_number,canonical_sha256,
                        logical_identity_sha256,plan_action,resolution_sha256,resolution)
                    VALUES (:org,:run,:preview,:digest,1,1,:file,1,1,:canonical,:identity,'CREATE',:badHash,CAST('{}' AS json))
                    """).param("org", fixture.org).param("run", run.id()).param("preview", previewId)
                    .param("digest", HASH).param("file", file).param("canonical", HASH).param("identity", HASH)
                    .param("badHash", HASH).update()).isInstanceOf(DataAccessException.class);
        }
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_preview_row(org_id,run_id,preview_id,preview_digest,
                    mapping_revision,validation_revision,file_id,scan_generation,record_number,canonical_sha256,
                    logical_identity_sha256,plan_action,resolution_sha256,resolution)
                VALUES (:org,:run,:preview,:digest,1,1,:file,1,1,:canonical,:identity,'CREATE',:resolutionHash,CAST('{}' AS json))
                """).param("org", fixture.org).param("run", run.id()).param("preview", previewId)
                .param("digest", HASH).param("file", file).param("canonical", HASH).param("identity", HASH)
                .param("resolutionHash", resolutionHash).update();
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
        return new PreparedImport(ready, file);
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
    private record PreviewPurgeAttempt(List<PreviewPayloadCandidate> selected,
            List<PreviewPayloadCandidate> purged) { }

    private static void awaitLatch(CountDownLatch latch, String operation) {
        try {
            if (!latch.await(15, TimeUnit.SECONDS)) throw new IllegalStateException(operation + " timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(operation + " was interrupted", interrupted);
        }
    }

    private static byte[] sha256(byte[] value) {
        try { return MessageDigest.getInstance("SHA-256").digest(value); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static byte[] framedSha256(String value) {
        byte[] bytes = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return sha256(ByteBuffer.allocate(Integer.BYTES + bytes.length).putInt(bytes.length).put(bytes).array());
    }

    private static String hex(byte[] value) { return java.util.HexFormat.of().formatHex(value); }

    private long storageUsage(UUID organization, String column) {
        if (!java.util.Set.of("preview_bytes", "evidence_bytes").contains(column)) {
            throw new IllegalArgumentException("Unexpected storage usage column");
        }
        return jdbc.sql("SELECT " + column + " FROM stockrescue.data_import_storage_usage WHERE org_id=:org")
                .param("org", organization).query(Long.class).single();
    }

    private boolean previewPayloadRetained(UUID organization, UUID run) {
        return jdbc.sql("SELECT count(*)>0 AND bool_and(resolution IS NOT NULL) "
                        + "FROM stockrescue.data_import_preview_row WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", run).query(Boolean.class).single();
    }

    private long previewRowCount(UUID organization, UUID run) {
        return jdbc.sql("SELECT count(*) FROM stockrescue.data_import_preview_row WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", run).query(Long.class).single();
    }

    private Instant ageRun(UUID organization, UUID run, Instant ageTo) throws Exception {
        try (var connection = java.sql.DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword())) {
            connection.setAutoCommit(false);
            try {
                try (var statement = connection.createStatement()) {
                    statement.execute("ALTER TABLE stockrescue.data_import_run DISABLE TRIGGER data_import_run_guard");
                    statement.execute("ALTER TABLE stockrescue.data_import_preview_manifest "
                            + "DISABLE TRIGGER data_import_preview_manifest_immutable");
                }
                try (var update = connection.prepareStatement("UPDATE stockrescue.data_import_run "
                        + "SET created_at=?,updated_at=? WHERE org_id=? AND id=?")) {
                    var timestamp = ageTo.atOffset(java.time.ZoneOffset.UTC);
                    update.setObject(1, timestamp);
                    update.setObject(2, timestamp);
                    update.setObject(3, organization);
                    update.setObject(4, run);
                    update.executeUpdate();
                }
                try (var update = connection.prepareStatement("UPDATE stockrescue.data_import_preview_manifest "
                        + "SET created_at=? WHERE org_id=? AND run_id=?")) {
                    update.setObject(1, ageTo.atOffset(java.time.ZoneOffset.UTC));
                    update.setObject(2, organization);
                    update.setObject(3, run);
                    update.executeUpdate();
                }
                try (var statement = connection.createStatement()) {
                    statement.execute("SET CONSTRAINTS ALL IMMEDIATE");
                    statement.execute("ALTER TABLE stockrescue.data_import_run ENABLE TRIGGER data_import_run_guard");
                    statement.execute("ALTER TABLE stockrescue.data_import_preview_manifest "
                            + "ENABLE TRIGGER data_import_preview_manifest_immutable");
                }
                connection.commit();
            } catch (Exception failure) {
                connection.rollback();
                throw failure;
            }
        }
        return jdbc.sql("SELECT updated_at FROM stockrescue.data_import_run WHERE org_id=:org AND id=:run")
                .param("org", organization).param("run", run)
                .query((row, index) -> row.getTimestamp("updated_at").toInstant()).single();
    }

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
