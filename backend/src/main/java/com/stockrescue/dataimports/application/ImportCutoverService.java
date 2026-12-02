package com.stockrescue.dataimports.application;

import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

import com.stockrescue.access.application.AccessPolicy;
import com.stockrescue.access.application.EffectivePermissions.OrganizationAction;
import com.stockrescue.access.application.EffectivePermissions.StoreAction;
import com.stockrescue.access.application.OrganizationAccess;
import com.stockrescue.access.application.OrganizationUnavailableException;
import com.stockrescue.dataimports.domain.ImportDataset;
import com.stockrescue.dataimports.domain.ImportRun;
import com.stockrescue.dataimports.domain.ImportRunStatus;
import com.stockrescue.dataimports.persistence.ImportProcessingRepository;
import com.stockrescue.dataimports.persistence.ImportRunRepository;
import com.stockrescue.platform.audit.AuditWriter;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Independent approval of an exact, current physical-count manifest. */
@Service
public class ImportCutoverService {
    private final AccessPolicy access;
    private final ImportRunRepository runs;
    private final ImportProcessingRepository processingRepository;
    private final ImportProcessingService processing;
    private final ImportRunActionPolicy actions;
    private final AuditWriter audit;

    public ImportCutoverService(AccessPolicy access, ImportRunRepository runs,
            ImportProcessingRepository processingRepository, ImportProcessingService processing,
            ImportRunActionPolicy actions, AuditWriter audit) {
        this.access = access;
        this.runs = runs;
        this.processingRepository = processingRepository;
        this.processing = processing;
        this.actions = actions;
        this.audit = audit;
    }

    @Transactional(timeout = 90, isolation = Isolation.REPEATABLE_READ)
    public CutoverApprovalView approve(UUID actor, UUID organization, UUID runId, CutoverApprovalRequest request) {
        if (request == null || !request.confirmed() || request.previewSha256() == null) invalid();
        byte[] supplied;
        try { supplied = HexFormat.of().parseHex(request.previewSha256()); }
        catch (IllegalArgumentException malformed) { throw new ImportFailure(ImportFailure.Kind.INVALID_INPUT); }
        if (supplied.length != 32) invalid();

        ImportRun run = runs.findForUpdate(organization, runId).orElseThrow(OrganizationUnavailableException::new);
        OrganizationAccess member = run.storeId() == null
                ? access.requireOrganizationAction(actor, organization, OrganizationAction.MANAGE_DATA_IMPORTS, true)
                : access.requireStore(actor, organization, run.storeId(), StoreAction.APPROVE_CUTOVER, true);
        if (run.dataset() != ImportDataset.OPENING_STOCK || run.storeId() == null) invalidTransition();
        if (run.status() == ImportRunStatus.COMMITTED || run.status() == ImportRunStatus.RECONCILED) {
            throw new ImportFailure(ImportFailure.Kind.CUTOVER_ALREADY_ACTIVATED);
        }
        if (run.previewDigest() == null || !MessageDigest.isEqual(run.previewDigest(), supplied)) stalePreview();

        var existing = processingRepository.cutoverApproval(organization, runId, supplied);
        if (existing.isPresent()) {
            if (run.status() != ImportRunStatus.READY_TO_COMMIT) invalidTransition();
            var approval = existing.orElseThrow();
            return new CutoverApprovalView(runId, approval.id(), HexFormat.of().formatHex(approval.previewDigest()),
                    HexFormat.of().formatHex(approval.scopeDigest()), run.status(), approval.approvedAt(), true,
                    approval.manifestId());
        }
        if (run.status() != ImportRunStatus.PREVIEWED) invalidTransition();

        ImportProcessingService.OpeningPreviewCheck current;
        try {
            current = processing.revalidateOpeningPreview(actor, organization, run);
        } catch (ImportFailure changed) {
            if (changed.kind() == ImportFailure.Kind.CONFLICT || changed.kind() == ImportFailure.Kind.STALE_PREVIEW) {
                throw new ImportFailure(ImportFailure.Kind.CUTOVER_SAFETY_EVIDENCE_CHANGED);
            }
            throw changed;
        }
        if (!MessageDigest.isEqual(current.preview().previewDigest(), supplied)) {
            throw new ImportFailure(ImportFailure.Kind.CUTOVER_SAFETY_EVIDENCE_CHANGED);
        }
        if (current.countManifest().countedByUserId().equals(actor)
                || current.confirmation().confirmedByUserId().equals(actor)) {
            throw new ImportFailure(ImportFailure.Kind.CUTOVER_INDEPENDENT_APPROVER_REQUIRED);
        }
        actions.require(actor, organization, runId, ImportRunActionPolicy.Action.APPROVE_CUTOVER);

        UUID approvalId = UUID.randomUUID();
        var manifest = current.countManifest();
        var auditId = audit.securityChangeWithId(actor, organization, "opening-cutover", runId,
                "OPENING_CUTOVER_APPROVED", Map.of("approvalId", approvalId,
                        "manifestId", manifest.id(), "manifestRevision", manifest.revision(),
                        "previewSha256", HexFormat.of().formatHex(manifest.previewDigest()),
                        "scopeSha256", HexFormat.of().formatHex(manifest.scopeDigest()),
                        "storeId", run.storeId()), "Physical opening count independently approved");
        processingRepository.insertCutoverApproval(approvalId, organization, runId, manifest,
                member.membershipId(), actor, auditId);
        runs.transition(run.readyToCommit(supplied), run.version());
        var saved = processingRepository.cutoverApproval(organization, runId, supplied)
                .orElseThrow(OrganizationUnavailableException::new);
        return new CutoverApprovalView(runId, saved.id(), HexFormat.of().formatHex(saved.previewDigest()),
                HexFormat.of().formatHex(saved.scopeDigest()), ImportRunStatus.READY_TO_COMMIT,
                saved.approvedAt(), false, saved.manifestId());
    }

    private static void invalid() { throw new ImportFailure(ImportFailure.Kind.INVALID_INPUT); }
    private static void invalidTransition() { throw new ImportFailure(ImportFailure.Kind.INVALID_TRANSITION); }
    private static void stalePreview() { throw new ImportFailure(ImportFailure.Kind.STALE_PREVIEW); }

    public record CutoverApprovalRequest(String previewSha256, boolean confirmed) { }
    public record CutoverApprovalView(UUID runId, UUID approvalId, String previewSha256, String scopeSha256,
            ImportRunStatus status, java.time.Instant approvedAt, boolean idempotentReplay, UUID countManifestId) { }
}
