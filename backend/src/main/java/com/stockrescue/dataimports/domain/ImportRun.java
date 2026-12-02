package com.stockrescue.dataimports.domain;

import java.security.MessageDigest;
import java.util.UUID;

/**
 * Import lifecycle aggregate. State changes are named operations so callers cannot set an arbitrary status.
 * Database versions provide the corresponding optimistic concurrency boundary.
 */
public record ImportRun(UUID organizationId, UUID id, UUID sourceId, UUID storeId, ImportDataset dataset,
        ImportRunStatus status, ImportRunStatus retryStatus, int mappingRevision, int validationRevision,
        byte[] previewDigest, UUID reconciliationRunId, UUID duplicateOfRunId, byte[] duplicateSemanticSha256,
        long version) {

    public ImportRun {
        if (organizationId == null || id == null || sourceId == null || dataset == null || status == null
                || version < 0 || mappingRevision < 0 || mappingRevision > 1000
                || validationRevision < 0 || validationRevision > 1000
                || (previewDigest != null && previewDigest.length != 32)
                || (dataset == ImportDataset.OPENING_STOCK && storeId == null)
                || (status == ImportRunStatus.RECONCILED) != (reconciliationRunId != null)
                || (status == ImportRunStatus.FAILED_RECOVERABLE) != (retryStatus != null)
                || retryStatus == ImportRunStatus.FAILED_RECOVERABLE || retryStatus == ImportRunStatus.FAILED_TERMINAL
                || retryStatus == ImportRunStatus.ABORTED || retryStatus == ImportRunStatus.REJECTED
                || retryStatus == ImportRunStatus.COMMITTED || retryStatus == ImportRunStatus.RECONCILED
                || retryStatus == ImportRunStatus.DUPLICATE
                || (status == ImportRunStatus.DUPLICATE) != (duplicateOfRunId != null
                        && duplicateSemanticSha256 != null && duplicateSemanticSha256.length == 32)
                || duplicateOfRunId == null && duplicateSemanticSha256 != null
                || duplicateSemanticSha256 != null && duplicateSemanticSha256.length != 32
                || duplicateOfRunId != null && duplicateOfRunId.equals(id)
                || (requiresPreview(status) && (previewDigest == null || mappingRevision == 0))) {
            throw new IllegalArgumentException("Invalid import run state");
        }
        previewDigest = previewDigest == null ? null : previewDigest.clone();
        duplicateSemanticSha256 = duplicateSemanticSha256 == null ? null : duplicateSemanticSha256.clone();
    }

    @Override
    public byte[] previewDigest() {
        return previewDigest == null ? null : previewDigest.clone();
    }

    @Override
    public byte[] duplicateSemanticSha256() {
        return duplicateSemanticSha256 == null ? null : duplicateSemanticSha256.clone();
    }

    public static ImportRun uploaded(UUID organizationId, UUID id, UUID sourceId, UUID storeId,
            ImportDataset dataset) {
        return new ImportRun(organizationId, id, sourceId, storeId, dataset, ImportRunStatus.UPLOADED,
                null, 0, 0, null, null, null, null, 0);
    }

    public ImportRun scanned() {
        require(status == ImportRunStatus.UPLOADED);
        return next(ImportRunStatus.SCANNED, null, mappingRevision, validationRevision, null, null);
    }

    /** A new mapping revision invalidates every validation, preview and approval derived from the prior mapping. */
    public ImportRun mapped(int nextRevision) {
        require(status.canBeRemapped());
        require(nextRevision == mappingRevision + 1 && nextRevision <= 1000);
        return next(ImportRunStatus.MAPPED, null, nextRevision, validationRevision, null, null);
    }

    public ImportRun validating() {
        require(status == ImportRunStatus.MAPPED);
        return next(ImportRunStatus.VALIDATING, null, mappingRevision, Math.incrementExact(validationRevision), null, null);
    }

    public ImportRun validationCompleted(boolean hasWarnings) {
        require(status == ImportRunStatus.VALIDATING);
        return next(hasWarnings ? ImportRunStatus.VALIDATED_WITH_WARNINGS : ImportRunStatus.VALIDATED,
                null, mappingRevision, validationRevision, null, null);
    }

    public ImportRun rejected() {
        require(status == ImportRunStatus.VALIDATING);
        return next(ImportRunStatus.REJECTED, null, mappingRevision, validationRevision, null, null);
    }

    public ImportRun previewed(byte[] digest) {
        require(status == ImportRunStatus.VALIDATED || status == ImportRunStatus.VALIDATED_WITH_WARNINGS);
        requireDigest(digest);
        return next(ImportRunStatus.PREVIEWED, null, mappingRevision, validationRevision, digest, null);
    }

    public ImportRun readyToCommit(byte[] reviewedDigest) {
        require(status == ImportRunStatus.PREVIEWED && sameDigest(previewDigest, reviewedDigest));
        return next(ImportRunStatus.READY_TO_COMMIT, null, mappingRevision, validationRevision, previewDigest, null);
    }

    public ImportRun committing(byte[] approvedDigest) {
        require(status == ImportRunStatus.READY_TO_COMMIT && sameDigest(previewDigest, approvedDigest));
        return next(ImportRunStatus.COMMITTING, null, mappingRevision, validationRevision, previewDigest, null);
    }

    public ImportRun committed() {
        require(status == ImportRunStatus.COMMITTING);
        return next(ImportRunStatus.COMMITTED, null, mappingRevision, validationRevision, previewDigest, null);
    }

    public ImportRun reconciled(UUID reconciliationId) {
        require(dataset == ImportDataset.OPENING_STOCK && status == ImportRunStatus.COMMITTED && reconciliationId != null);
        return next(ImportRunStatus.RECONCILED, null, mappingRevision, validationRevision, previewDigest, reconciliationId);
    }

    public ImportRun duplicateOf(UUID originalRunId, byte[] semanticSha256) {
        require(status == ImportRunStatus.READY_TO_COMMIT && originalRunId != null && !id.equals(originalRunId)
                && semanticSha256 != null && semanticSha256.length == 32);
        return new ImportRun(organizationId, id, sourceId, storeId, dataset, ImportRunStatus.DUPLICATE,
                null, mappingRevision, validationRevision, previewDigest, null, originalRunId, semanticSha256,
                Math.incrementExact(version));
    }

    public ImportRun recoverableFailure() {
        require(!status.terminal() && status != ImportRunStatus.FAILED_RECOVERABLE
                && status != ImportRunStatus.FAILED_TERMINAL && status != ImportRunStatus.ABORTED);
        return next(ImportRunStatus.FAILED_RECOVERABLE, status, mappingRevision, validationRevision, previewDigest, null);
    }

    public ImportRun retry() {
        require(status == ImportRunStatus.FAILED_RECOVERABLE);
        return next(retryStatus, null, mappingRevision, validationRevision, previewDigest, null);
    }

    public ImportRun terminalFailure() {
        require(!status.terminal() && status != ImportRunStatus.FAILED_RECOVERABLE
                && status != ImportRunStatus.FAILED_TERMINAL && status != ImportRunStatus.ABORTED);
        return next(ImportRunStatus.FAILED_TERMINAL, null, mappingRevision, validationRevision, previewDigest, null);
    }

    public ImportRun abort() {
        require(!status.terminal() && status != ImportRunStatus.COMMITTING
                && status != ImportRunStatus.FAILED_TERMINAL && status != ImportRunStatus.ABORTED);
        return next(ImportRunStatus.ABORTED, null, mappingRevision, validationRevision, previewDigest, null);
    }

    private ImportRun next(ImportRunStatus nextStatus, ImportRunStatus nextRetryStatus, int nextMappingRevision,
            int nextValidationRevision, byte[] nextPreviewDigest, UUID nextReconciliationRunId) {
        return new ImportRun(organizationId, id, sourceId, storeId, dataset, nextStatus, nextRetryStatus,
                nextMappingRevision, nextValidationRevision, nextPreviewDigest, nextReconciliationRunId,
                duplicateOfRunId, duplicateSemanticSha256, Math.incrementExact(version));
    }

    private static boolean requiresPreview(ImportRunStatus value) {
        return value == ImportRunStatus.PREVIEWED || value == ImportRunStatus.READY_TO_COMMIT
                || value == ImportRunStatus.COMMITTING || value == ImportRunStatus.COMMITTED
                || value == ImportRunStatus.RECONCILED || value == ImportRunStatus.DUPLICATE;
    }

    private static boolean sameDigest(byte[] left, byte[] right) {
        return left != null && right != null && MessageDigest.isEqual(left, right);
    }

    private static void requireDigest(byte[] digest) {
        if (digest == null || digest.length != 32) throw new IllegalArgumentException("Preview digest must be SHA-256");
    }

    private static void require(boolean condition) {
        if (!condition) throw new IllegalStateException("Import run transition is not allowed");
    }
}
