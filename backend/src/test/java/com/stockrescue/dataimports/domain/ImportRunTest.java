package com.stockrescue.dataimports.domain;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ImportRunTest {
    private static final byte[] PREVIEW = new byte[32];

    @Test
    void mappedDataMustBeValidatedAndReviewedBeforeActivation() {
        var run = uploaded(ImportDataset.PRODUCTS).scanned().mapped(1).validating()
                .validationCompleted(false).previewed(PREVIEW).readyToCommit(PREVIEW).committing(PREVIEW).committed();

        assertThat(run.status()).isEqualTo(ImportRunStatus.COMMITTED);
        assertThat(run.mappingRevision()).isEqualTo(1);
        assertThat(run.validationRevision()).isEqualTo(1);
        assertThat(run.version()).isEqualTo(8);
    }

    @Test
    void remappingInvalidatesThePriorPreviewAndRequiresFreshValidation() {
        var previewed = uploaded(ImportDataset.LOTS).scanned().mapped(1).validating()
                .validationCompleted(true).previewed(PREVIEW);

        var remapped = previewed.mapped(2);

        assertThat(remapped.status()).isEqualTo(ImportRunStatus.MAPPED);
        assertThat(remapped.previewDigest()).isNull();
        assertThat(remapped.mappingRevision()).isEqualTo(2);
        assertThat(remapped.validating().validationRevision()).isEqualTo(2);
        byte[] staleDigest = new byte[32];
        staleDigest[0] = 1;
        assertThatThrownBy(() -> previewed.readyToCommit(staleDigest))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void recoverableFailuresResumeOnlyTheRecordedStateAndOpeningNeedsReconciliation() {
        var validating = uploaded(ImportDataset.OPENING_STOCK).scanned().mapped(1).validating();
        var retry = validating.recoverableFailure().retry();
        var committed = retry.validationCompleted(false).previewed(PREVIEW).readyToCommit(PREVIEW)
                .committing(PREVIEW).committed();

        assertThat(retry.status()).isEqualTo(ImportRunStatus.VALIDATING);
        assertThat(retry.validationRevision()).isEqualTo(validating.validationRevision());
        assertThat(committed.status()).isEqualTo(ImportRunStatus.COMMITTED);
        assertThatThrownBy(() -> committed.reconciled(null)).isInstanceOf(IllegalStateException.class);
        assertThat(committed.reconciled(UUID.randomUUID()).status()).isEqualTo(ImportRunStatus.RECONCILED);
        assertThatThrownBy(() -> uploaded(ImportDataset.PRODUCTS).scanned().mapped(1).validating()
                .validationCompleted(false).previewed(PREVIEW).readyToCommit(PREVIEW).committing(PREVIEW)
                .committed().reconciled(UUID.randomUUID())).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void lifecycleRejectsSkippedStagesStalePreviewsAndInvalidOpeningScope() {
        var uploaded = uploaded(ImportDataset.PRODUCTS);

        assertThatThrownBy(uploaded::validating).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> uploaded.scanned().mapped(2)).isInstanceOf(IllegalStateException.class);
        byte[] staleDigest = new byte[32];
        staleDigest[0] = 1;
        assertThatThrownBy(() -> uploaded.scanned().mapped(1).validating().validationCompleted(false)
                .previewed(PREVIEW).readyToCommit(staleDigest)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> ImportRun.uploaded(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null,
                ImportDataset.OPENING_STOCK)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> uploaded.scanned().mapped(1).validating().validationCompleted(false).previewed(new byte[1]))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @EnumSource(ImportRunStatus.class)
    void readLifecycleRequiresCompletedValidationEvidenceForEveryStatus(ImportRunStatus status) {
        boolean completed = switch (status) {
            case VALIDATED, VALIDATED_WITH_WARNINGS, PREVIEWED, READY_TO_COMMIT, COMMITTING,
                    COMMITTED, RECONCILED, DUPLICATE -> true;
            default -> false;
        };
        assertThat(status.hasCompletedValidation(1, null, false, false)).isEqualTo(completed);
        assertThat(status.hasCompletedValidation(0, null, true, true)).isFalse();
        assertThat(status.exposesCurrentPreview())
                .isEqualTo(status == ImportRunStatus.PREVIEWED || status == ImportRunStatus.READY_TO_COMMIT);
    }

    @Test
    void recoverableAndAbortedReadLifecycleUsesPersistedValidationEvidence() {
        assertThat(ImportRunStatus.FAILED_RECOVERABLE.hasCompletedValidation(1, ImportRunStatus.MAPPED,
                false, false)).isFalse();
        assertThat(ImportRunStatus.FAILED_RECOVERABLE.hasCompletedValidation(1, ImportRunStatus.READY_TO_COMMIT,
                true, false)).isTrue();
        assertThat(ImportRunStatus.DUPLICATE.hasCompletedValidation(1, null, true, false)).isTrue();
        assertThat(ImportRunStatus.ABORTED.hasCompletedValidation(1, null, false, false)).isFalse();
        assertThat(ImportRunStatus.ABORTED.hasCompletedValidation(1, null, false, true)).isTrue();
        assertThat(ImportRunStatus.FAILED_TERMINAL.hasCompletedValidation(1, null, false, false)).isFalse();
    }

    private static ImportRun uploaded(ImportDataset dataset) {
        return ImportRun.uploaded(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                dataset == ImportDataset.OPENING_STOCK ? UUID.randomUUID() : null, dataset);
    }
}
