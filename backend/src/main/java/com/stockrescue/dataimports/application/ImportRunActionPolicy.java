package com.stockrescue.dataimports.application;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.stockrescue.access.application.AccessPolicy;
import com.stockrescue.access.application.EffectivePermissions.OrganizationAction;
import com.stockrescue.access.application.EffectivePermissions.StoreAction;
import com.stockrescue.dataimports.domain.ImportDataset;
import com.stockrescue.dataimports.domain.ImportRunStatus;
import com.stockrescue.dataimports.persistence.DataImportOutboxRepository;
import com.stockrescue.dataimports.persistence.ImportActivationRepository;
import com.stockrescue.dataimports.persistence.ImportProcessingRepository;
import com.stockrescue.dataimports.persistence.ImportRunRepository;
import com.stockrescue.dataimports.persistence.ImportStagingRepository;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

/** Current, run-scoped action hints. Command services continue to enforce their own locked invariants. */
@Service
public class ImportRunActionPolicy {
    public enum Action {
        READ_RUN, READ_RAW_ROWS, READ_MAPPING, READ_ISSUES, DOWNLOAD_ISSUE_REPORT, READ_PREVIEW,
        READ_EVENT_DELIVERY, RECOVER_ACTIVATION_OUTCOME, REDRIVE_EVENT,
        EDIT_MAPPING, VALIDATE, CREATE_PREVIEW, CONFIRM_PREVIEW, APPROVE_CUTOVER,
        ACTIVATE, ABORT
    }

    private final AccessPolicy access;
    private final ImportRunRepository runs;
    private final ImportStagingRepository staging;
    private final ImportProcessingRepository processing;
    private final ImportActivationRepository activation;
    private final DataImportOutboxRepository outbox;
    private final ImportCapacityPolicy capacity;

    public ImportRunActionPolicy(AccessPolicy access, ImportRunRepository runs, ImportStagingRepository staging,
            ImportProcessingRepository processing, ImportActivationRepository activation,
            DataImportOutboxRepository outbox, ImportCapacityPolicy capacity) {
        this.access = access;
        this.runs = runs;
        this.staging = staging;
        this.processing = processing;
        this.activation = activation;
        this.outbox = outbox;
        this.capacity = capacity;
    }

    public List<Action> allowed(UUID actor, UUID organization, UUID runId) {
        var detail = runs.detail(organization, runId).orElseThrow(
                com.stockrescue.access.application.OrganizationUnavailableException::new);
        var file = staging.file(organization, runId).orElseThrow(
                com.stockrescue.access.application.OrganizationUnavailableException::new);
        boolean storeScoped = isStoreScoped(detail.dataset());
        var storeActions = storeScoped ? access.currentStoreActions(actor, organization, detail.storeId()) : List.<StoreAction>of();
        boolean canRead = storeScoped ? storeActions.contains(StoreAction.READ_STORE)
                : access.permissions(actor, organization).organizationActions().contains(OrganizationAction.MANAGE_DATA_IMPORTS);
        if (!canRead) return List.of();
        boolean canPrepare = storeScoped ? storeActions.contains(StoreAction.PREPARE_DATA_IMPORT)
                : access.permissions(actor, organization).organizationActions().contains(OrganizationAction.MANAGE_DATA_IMPORTS);
        boolean canApprove = storeScoped && storeActions.contains(StoreAction.APPROVE_CUTOVER);
        var result = new ArrayList<Action>();
        result.add(Action.READ_RUN);
        if (file.retained() && canPrepare) result.add(Action.READ_RAW_ROWS);
        result.add(Action.READ_MAPPING);
        if (hasCompletedValidation(detail)) {
            result.add(Action.READ_ISSUES);
            result.add(Action.DOWNLOAD_ISSUE_REPORT);
        }

        ImportProcessingRepository.PreviewManifest manifest = null;
        ImportProcessingRepository.Confirmation confirmation = null;
        ImportProcessingRepository.OpeningManifest count = null;
        ImportProcessingRepository.CutoverApproval approval = null;
        boolean exactPreview = false;
        if (detail.previewDigest() != null) {
            manifest = processing.preview(organization, runId, detail.previewDigest()).orElse(null);
            exactPreview = manifest != null && manifest.mappingRevision() == detail.mappingRevision()
                    && manifest.validationRevision() == detail.validationRevision();
            if (exactPreview) {
                result.add(Action.READ_PREVIEW);
                confirmation = processing.confirmation(organization, runId, manifest.id()).orElse(null);
                if (detail.dataset() == ImportDataset.OPENING_STOCK) {
                    count = processing.openingManifest(organization, runId, detail.previewDigest()).orElse(null);
                    approval = processing.cutoverApproval(organization, runId, detail.previewDigest()).orElse(null);
                }
            }
        }

        boolean withinCapacity = detail.sourceRecordCount() <= capacity.maximumActivationRecords(detail.dataset());
        boolean currentConfirmation = exactPreview && confirmation != null
                && confirmation.mappingRevision() == manifest.mappingRevision()
                && MessageDigest.isEqual(confirmation.previewDigest(), detail.previewDigest())
                && (manifest.warningCount() == 0 || confirmation.acknowledgedWarnings());
        if (canPrepare && file.retained() && detail.status().canBeRemapped()) result.add(Action.EDIT_MAPPING);
        if (canPrepare && file.retained() && detail.status() == ImportRunStatus.MAPPED && withinCapacity) result.add(Action.VALIDATE);
        if (canPrepare && file.retained() && withinCapacity
                && (detail.status() == ImportRunStatus.VALIDATED || detail.status() == ImportRunStatus.VALIDATED_WITH_WARNINGS)
                && detail.blockingCount() == 0) result.add(Action.CREATE_PREVIEW);
        if (canPrepare && file.retained() && withinCapacity && exactPreview
                && detail.status() == ImportRunStatus.PREVIEWED && confirmation == null)
            result.add(Action.CONFIRM_PREVIEW);

        if (detail.dataset() == ImportDataset.OPENING_STOCK && canApprove && exactPreview
                && withinCapacity && detail.status() == ImportRunStatus.PREVIEWED && currentConfirmation && count != null
                && count.mappingRevision() == manifest.mappingRevision()
                && MessageDigest.isEqual(count.previewDigest(), detail.previewDigest())
                && !count.countedByUserId().equals(actor) && !confirmation.confirmedByUserId().equals(actor)
                && approval == null) {
            result.add(Action.APPROVE_CUTOVER);
        }

        boolean hasValidOpeningApproval = detail.dataset() != ImportDataset.OPENING_STOCK
                || count != null && approval != null && approval.confirmed()
                    && approval.manifestId().equals(count.id())
                    && count.mappingRevision() == (manifest == null ? -1 : manifest.mappingRevision())
                    && MessageDigest.isEqual(count.previewDigest(), detail.previewDigest())
                    && MessageDigest.isEqual(approval.previewDigest(), detail.previewDigest())
                    && MessageDigest.isEqual(approval.scopeDigest(), count.scopeDigest());
        boolean activationPermission = detail.dataset() == ImportDataset.OPENING_STOCK ? canApprove : canPrepare;
        if (activationPermission && exactPreview && currentConfirmation && withinCapacity && hasValidOpeningApproval
                && detail.status() == ImportRunStatus.READY_TO_COMMIT) result.add(Action.ACTIVATE);

        if (canPrepare && detail.status() != ImportRunStatus.COMMITTING && !detail.status().terminal()) result.add(Action.ABORT);
        if (detail.status() == ImportRunStatus.COMMITTED || detail.status() == ImportRunStatus.RECONCILED) {
            result.add(Action.READ_EVENT_DELIVERY);
        }
        if (detail.duplicateOfRunId() != null || activation.outcome(organization, runId).isPresent()) {
            result.add(Action.RECOVER_ACTIVATION_OUTCOME);
        }
        if (access.permissions(actor, organization).organization().role()
                == com.stockrescue.access.application.OrganizationAccess.OrganizationRole.ORG_ADMIN) {
            var delivery = outbox.status(organization, runId);
            if (delivery != null && "PARKED".equals(delivery.state())) result.add(Action.REDRIVE_EVENT);
        }
        return List.copyOf(result);
    }

    public void require(UUID actor, UUID organization, UUID runId, Action action) {
        var run = runs.detail(organization, runId).orElseThrow(
                com.stockrescue.access.application.OrganizationUnavailableException::new);
        if ("IMPORT_RUN_EXPIRED".equals(run.failureCode()) && mutatesImport(action)) {
            throw new ImportFailure(ImportFailure.Kind.RUN_EXPIRED);
        }
        if (!allowed(actor, organization, runId).contains(action)) {
            throw new ImportFailure(ImportFailure.Kind.INVALID_TRANSITION);
        }
    }

    private static boolean mutatesImport(Action action) {
        return switch (action) {
            case EDIT_MAPPING, VALIDATE, CREATE_PREVIEW, CONFIRM_PREVIEW, APPROVE_CUTOVER, ACTIVATE, ABORT -> true;
            default -> false;
        };
    }

    public boolean canUpload(UUID actor, UUID organization, ImportDataset dataset, UUID storeId) {
        if (isStoreScoped(dataset)) {
            return storeId != null && access.currentStoreActions(actor, organization, storeId)
                    .contains(StoreAction.PREPARE_DATA_IMPORT);
        }
        return storeId == null && access.permissions(actor, organization).organizationActions()
                .contains(OrganizationAction.MANAGE_DATA_IMPORTS);
    }

    public void requireUpload(UUID actor, UUID organization, ImportDataset dataset, UUID storeId) {
        if (!canUpload(actor, organization, dataset, storeId)) throw new AccessDeniedException("Action unavailable");
    }

    private static boolean hasCompletedValidation(ImportRunRepository.RunDetail run) {
        return run.validationRevision() > 0 && (run.status() == ImportRunStatus.VALIDATED
                || run.status() == ImportRunStatus.VALIDATED_WITH_WARNINGS || run.status() == ImportRunStatus.PREVIEWED
                || run.status() == ImportRunStatus.READY_TO_COMMIT || run.status() == ImportRunStatus.COMMITTING
                || run.status() == ImportRunStatus.COMMITTED || run.status() == ImportRunStatus.RECONCILED
                || run.status() == ImportRunStatus.DUPLICATE
                || run.status() == ImportRunStatus.FAILED_RECOVERABLE || run.status() == ImportRunStatus.FAILED_TERMINAL
                || run.status() == ImportRunStatus.ABORTED);
    }

    private static boolean isStoreScoped(ImportDataset dataset) {
        return dataset == ImportDataset.LOTS || dataset == ImportDataset.OPENING_STOCK
                || dataset == ImportDataset.DAILY_SALES || dataset == ImportDataset.AVAILABILITY;
    }
}
