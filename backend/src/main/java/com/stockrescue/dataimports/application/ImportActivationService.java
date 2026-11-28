package com.stockrescue.dataimports.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.HexFormat;

import com.stockrescue.access.application.AccessPolicy;
import com.stockrescue.access.application.EffectivePermissions.OrganizationAction;
import com.stockrescue.access.application.EffectivePermissions.StoreAction;
import com.stockrescue.access.application.OrganizationAccess;
import com.stockrescue.access.application.OrganizationUnavailableException;
import com.stockrescue.catalog.application.FoodSafetyProductClassificationConfirmationService;
import com.stockrescue.catalog.application.LotData;
import com.stockrescue.catalog.application.LotService;
import com.stockrescue.catalog.application.ProductData;
import com.stockrescue.catalog.application.ProductService;
import com.stockrescue.catalog.application.SourceEvidenceData;
import com.stockrescue.catalog.application.SourceEvidenceService;
import com.stockrescue.catalog.domain.DateMarking;
import com.stockrescue.catalog.domain.DateMarkingType;
import com.stockrescue.catalog.domain.DatePrecision;
import com.stockrescue.catalog.domain.EvidenceProvenance;
import com.stockrescue.catalog.domain.LotIdentityState;
import com.stockrescue.catalog.domain.ProductCategory;
import com.stockrescue.dataimports.domain.ImportDataset;
import com.stockrescue.dataimports.domain.ImportRun;
import com.stockrescue.dataimports.domain.ImportRunStatus;
import com.stockrescue.dataimports.persistence.ImportActivationRepository;
import com.stockrescue.dataimports.persistence.ImportRunRepository;
import com.stockrescue.dataimports.messaging.DataImportActivatedEvent;
import com.stockrescue.dataimports.messaging.DataImportEventCodec;
import com.stockrescue.inventory.application.InventoryCommands.OpeningBalance;
import com.stockrescue.inventory.application.InventoryCommands.OpeningBalanceLine;
import com.stockrescue.inventory.application.InventoryCommands.OpeningBalancePosition;
import com.stockrescue.inventory.application.InventoryCommands.OpeningBalanceResult;
import com.stockrescue.inventory.application.InventoryReconciliationService;
import com.stockrescue.inventory.application.InventoryOpeningPort;
import com.stockrescue.inventory.domain.InventoryFailure;
import com.stockrescue.platform.audit.AuditWriter;
import com.stockrescue.saleshistory.application.SalesHistoryService;
import com.stockrescue.saleshistory.domain.ObservationKind;
import com.stockrescue.stores.application.OperationalConfiguration.TemperatureClass;
import com.stockrescue.stores.application.StoreService;
import com.stockrescue.stores.domain.StoreData;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.slf4j.MDC;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** Atomically activates one exact reviewed run through the owning domain application services. */
@Service
public class ImportActivationService {
    private static final int MAX_ACTIVATION_RECORDS = 500;
    private final AccessPolicy access;
    private final ImportRunRepository runs;
    private final ImportProcessingService processing;
    private final StoreService stores;
    private final ProductService products;
    private final LotService lots;
    private final SourceEvidenceService sourceEvidence;
    private final ImportActivationRepository activation;
    private final InventoryOpeningPort inventory;
    private final InventoryReconciliationService reconciliations;
    private final SalesHistoryService salesHistory;
    private final AuditWriter audit;
    private final DataImportMetrics metrics;
    private final ObjectMapper json;
    private final DataImportEventCodec eventCodec;
    private final Clock clock;
    private final int activationLimit;

    public ImportActivationService(AccessPolicy access, ImportRunRepository runs, ImportProcessingService processing,
            StoreService stores, ProductService products, LotService lots, SourceEvidenceService sourceEvidence,
            ImportActivationRepository activation, InventoryOpeningPort inventory,
            InventoryReconciliationService reconciliations, SalesHistoryService salesHistory, AuditWriter audit, ObjectMapper json,
            DataImportEventCodec eventCodec, Clock clock, DataImportMetrics metrics,
            @Value("${stockrescue.data-import.activation.max-records:500}") int activationLimit) {
        this.access = access;
        this.runs = runs;
        this.processing = processing;
        this.stores = stores;
        this.products = products;
        this.lots = lots;
        this.sourceEvidence = sourceEvidence;
        this.activation = activation;
        this.inventory = inventory;
        this.reconciliations = reconciliations;
        this.salesHistory = salesHistory;
        this.audit = audit;
        this.json = json;
        this.eventCodec=eventCodec;
        this.clock=clock;
        this.metrics=metrics;
        this.activationLimit = Math.max(1, Math.min(MAX_ACTIVATION_RECORDS, activationLimit));
    }

    @Transactional(timeout = 90, isolation = Isolation.READ_COMMITTED)
    public ActivationResult activate(UUID actor, UUID organization, UUID runId) {
        var sample = metrics.start();
        boolean succeeded = false;
        try {
            var result = activateImport(actor, organization, runId);
            succeeded = true;
            return result;
        } finally {
            metrics.finish(sample, DataImportMetrics.Operation.ACTIVATE, succeeded);
        }
    }

    private ActivationResult activateImport(UUID actor, UUID organization, UUID runId) {
        var run = runs.findForUpdate(organization, runId).orElseThrow(OrganizationUnavailableException::new);
        OrganizationAccess membership = authorize(actor, organization, run);
        if (run.status() == ImportRunStatus.COMMITTED || run.status() == ImportRunStatus.RECONCILED) {
            var saved = activation.outcome(organization, runId).orElseThrow(OrganizationUnavailableException::new);
            if (!MessageDigest.isEqual(saved.previewDigest(), run.previewDigest())) conflict();
            metrics.replayed(DataImportMetrics.RecoveryOperation.ACTIVATION);
            return result(run, saved, true);
        }
        if (run.status() != ImportRunStatus.READY_TO_COMMIT
                || !List.of(ImportDataset.STORES, ImportDataset.PRODUCTS, ImportDataset.LOTS,
                        ImportDataset.OPENING_STOCK, ImportDataset.DAILY_SALES, ImportDataset.AVAILABILITY).contains(run.dataset())) conflict();
        var runDetail = runs.detail(organization, runId).orElseThrow(OrganizationUnavailableException::new);
        if (runDetail.sourceRecordCount() > activationLimit) {
            throw new ImportFailure(ImportFailure.Kind.ACTIVATION_LIMIT);
        }

        var plan = processing.activationPlan(actor, organization, run);
        if (plan.rows().isEmpty() || plan.rows().size() != runDetail.sourceRecordCount()
                || plan.rows().size() > activationLimit) {
            throw new ImportFailure(ImportFailure.Kind.ACTIVATION_LIMIT);
        }

        var committing = run.committing(run.previewDigest());
        runs.transition(committing, run.version());
        if (run.dataset() == ImportDataset.OPENING_STOCK) {
            return activateOpening(actor, organization, run, committing, membership, plan);
        }
        int created = 0;
        int reused = 0;
        for (var row : plan.rows()) {
            boolean historical = run.dataset() == ImportDataset.DAILY_SALES || run.dataset() == ImportDataset.AVAILABILITY;
            var applied = historical ? applyObservation(organization, run, row, plan.manifest())
                    : apply(actor, organization, run, row, plan.storeMode());
            boolean expectedCreate = "CREATE".equals(row.planAction());
            if (!historical && expectedCreate != applied.created()) conflict();
            if (historical && !List.of("OBSERVE", "REUSE").contains(row.planAction())) conflict();
            var claim = historical ? applied.identityClaim() : activation.bind(organization, run.sourceId(), run.dataset(),
                    externalId(run.dataset(), row.values()), applied.entityType(), applied.entityId(), run.id(), row.fileId(),
                    row.recordNumber(), run.mappingRevision(), plan.manifest().schemaVersion(), row.rawSha256(), row.canonicalSha256());
            if (applied.created()) created++;
            else reused++;
            if (run.dataset() == ImportDataset.LOTS && claim.created()) registerSourceEvidence(actor, organization,
                    run, row, applied.entityId());
        }

        var outcome = new LinkedHashMap<String, Object>();
        outcome.put("dataset", run.dataset().name());
        outcome.put("previewSha256", hex(run.previewDigest()));
        outcome.put("normalizedSha256", hex(plan.manifest().normalizedFingerprint()));
        outcome.put("mappingRevision", run.mappingRevision());
        outcome.put("schemaVersion", plan.manifest().schemaVersion());
        outcome.put("recordCount", plan.rows().size());
        outcome.put("createdCount", created);
        outcome.put("reusedCount", reused);
        outcome.put("manifestId", plan.manifest().id());
        if (run.dataset() == ImportDataset.DAILY_SALES || run.dataset() == ImportDataset.AVAILABILITY) {
            outcome.put("observationCount", plan.rows().size());
        }
        outcome.put("storeCreationMode", plan.storeMode() == null ? "NOT_APPLICABLE" : plan.storeMode().name());
        var auditId = audit.securityChangeWithId(actor, organization, "data-import-activation", runId,
                "IMPORT_ACTIVATED", Map.of("outcome", "SUCCEEDED", "dataset", run.dataset().name(),
                        "previewSha256", hex(run.previewDigest()), "recordCount", plan.rows().size(),
                        "createdCount", created, "reusedCount", reused), "Reviewed data import activated");
        activation.insertOutcome(organization, runId, run.storeId(), run.previewDigest(), outcome, auditId,
                membership.membershipId(), actor);
        var committed=committing.committed();
        var eventRecord=event(organization,runId,committed.version(),auditId,run.dataset(),run.storeId(),
                plan.manifest().id(),plan.rows().size(),run.previewDigest(),null);
        activation.insertOutboxEvent(eventRecord.eventId(),organization,runId,eventCodec.encode(eventRecord));
        runs.transition(committed,committing.version());
        var saved = activation.outcome(organization, runId).orElseThrow(OrganizationUnavailableException::new);
        return result(committed, saved, false);
    }

    private ActivationResult activateOpening(UUID actor,UUID organization,ImportRun run,ImportRun committing,
            OrganizationAccess membership,ImportProcessingService.ActivationPlan plan) {
        if(plan.countManifest()==null || plan.approval()==null || plan.rows().isEmpty()
                || plan.rows().size()!=plan.countManifest().declaredPositionCount()) conflict();
        OpeningBalanceResult posted;
        try {
            posted=inventory.activateOpeningBalance(actor,organization,run.storeId(),openingBalance(run,plan));
        } catch (InventoryFailure noLongerEligible) {
            throw new ImportFailure(ImportFailure.Kind.CONFLICT);
        }
        if(posted.countLineCount()!=plan.countManifest().declaredPositionCount()
                || posted.totalUnits()!=plan.countManifest().declaredPhysicalUnits()) conflict();

        var reconciliation=reconciliations.reconcile(actor,organization,run.storeId());
        if(!"CLEAN".equals(reconciliation.severity())
                || reconciliation.checkedPositions()!=plan.countManifest().declaredPositionCount()) conflict();

        var outcome=new LinkedHashMap<String,Object>();
        outcome.put("dataset",ImportDataset.OPENING_STOCK.name());
        outcome.put("previewSha256",hex(run.previewDigest()));
        outcome.put("normalizedSha256",hex(plan.manifest().normalizedFingerprint()));
        outcome.put("mappingRevision",run.mappingRevision());
        outcome.put("schemaVersion",plan.manifest().schemaVersion());
        outcome.put("recordCount",plan.rows().size());
        outcome.put("createdCount",0);
        outcome.put("reusedCount",0);
        outcome.put("openingBalanceCount",posted.countLineCount());
        outcome.put("physicalUnits",posted.totalUnits());
        outcome.put("openingCommandId",posted.commandId());
        outcome.put("movementId",posted.movementId());
        outcome.put("manifestId",plan.countManifest().id());
        outcome.put("approvalId",plan.approval().id());
        outcome.put("scopeSha256",HexFormat.of().formatHex(plan.countManifest().scopeDigest()));
        outcome.put("cutoverAt",plan.countManifest().cutoverAt().toString());
        outcome.put("storeTimezone",plan.countManifest().storeTimezone());
        outcome.put("reconciliationRunId",reconciliation.id());
        outcome.put("reconciliationSeverity",reconciliation.severity());
        var outcomeAudit=audit.securityChangeWithId(actor,organization,"data-import-activation",run.id(),
                "IMPORT_ACTIVATED",Map.of("outcome","SUCCEEDED","dataset",run.dataset().name(),
                        "previewSha256",hex(run.previewDigest()),"recordCount",plan.rows().size(),
                        "openingBalanceCount",posted.countLineCount(),"physicalUnits",posted.totalUnits(),
                        "reconciliationRunId",reconciliation.id()),"Approved opening import activated and reconciled");
        activation.insertOpeningOutcome(organization,run.id(),run.storeId(),plan.approval().id(),run.previewDigest(),
                plan.countManifest().scopeDigest(),outcome,outcomeAudit,membership.membershipId(),actor);
        var committed=committing.committed();
        var reconciled=committed.reconciled(reconciliation.id());
        var eventRecord=event(organization,run.id(),reconciled.version(),outcomeAudit,run.dataset(),run.storeId(),
                plan.countManifest().id(),plan.rows().size(),run.previewDigest(),plan.countManifest().scopeDigest());
        activation.insertOutboxEvent(eventRecord.eventId(),organization,run.id(),eventCodec.encode(eventRecord));
        runs.transition(committed,committing.version());
        runs.transition(reconciled,committed.version());
        UUID cutoverAudit=audit.securityChangeWithId(actor,organization,"opening-cutover",run.id(),
                "OPENING_CUTOVER_ACTIVATED",Map.of("approvalId",plan.approval().id(),
                        "manifestId",plan.countManifest().id(),"previewSha256",hex(run.previewDigest()),
                        "scopeSha256",HexFormat.of().formatHex(plan.countManifest().scopeDigest()),
                        "commandId",posted.commandId(),"movementId",posted.movementId(),
                        "reconciliationRunId",reconciliation.id(),"physicalUnits",posted.totalUnits(),
                        "countLineCount",posted.countLineCount()),"Approved physical opening reconciled cleanly");
        UUID activationId=UUID.randomUUID();
        activation.insertCutoverActivation(activationId,organization,run.id(),run.storeId(),plan.countManifest(),
                plan.approval(),posted.commandId(),posted.movementId(),reconciliation.id(),cutoverAudit,
                membership.membershipId(),actor);
        activation.insertCutoverCountLines(organization,run.id(),run.storeId(),activationId,posted.movementId(),
                cutoverCountLines(plan.rows(),posted.positions()));
        var saved=activation.outcome(organization,run.id()).orElseThrow(OrganizationUnavailableException::new);
        return result(reconciled,saved,false);
    }

    private DataImportActivatedEvent event(UUID organization,UUID run,long aggregateVersion,UUID causation,
            ImportDataset dataset,UUID store,UUID manifest,int acceptedRows,byte[] previewDigest,byte[] scopeDigest) {
        return new DataImportActivatedEvent(deterministicId(organization,run,"ImportActivated"),
                DataImportEventCodec.EVENT_TYPE,1,clock.instant(),organization,"DATA_IMPORT_RUN",run,aggregateVersion,
                MDC.get("correlationId"),causation,"INTERNAL",new DataImportActivatedEvent.Data(
                        deterministicId(organization,run,"ImportActivation"),dataset.name(),store,manifest,acceptedRows,
                        HexFormat.of().formatHex(previewDigest),scopeDigest==null?null:HexFormat.of().formatHex(scopeDigest)));
    }

    private static OpeningBalance openingBalance(ImportRun run,ImportProcessingService.ActivationPlan plan) {
        var manifest=plan.countManifest();
        var lines=plan.rows().stream().map(row->new OpeningBalanceLine(row.fileId(),1,row.recordNumber(),
                resolvedId(row,"locationId"),resolvedId(row,"productId"),resolvedId(row,"lotId"),
                Long.parseLong(row.values().get("quantity")),row.values().get("source_reference"),
                resolvedLong(row,"storeVersion"),resolvedLong(row,"productVersion"),resolvedLong(row,"lotVersion"),
                resolvedLong(row,"locationVersion"),resolvedText(row,"policyId"),resolvedLong(row,"policyVersion"),
                resolvedText(row,"classificationConfirmationId"),resolvedLong(row,"classificationProductVersion"))).toList();
        return new OpeningBalance(deterministicId(run.organizationId(),run.id(),"OPENING_BALANCE"),run.id(),manifest.id(),
                plan.approval().id(),manifest.previewDigest(),manifest.scopeDigest(),manifest.cutoverAt(),manifest.storeTimezone(),
                manifest.sourceDocumentType(),manifest.sourceDocumentReference(),lines);
    }

    private static List<ImportActivationRepository.CutoverCountLine> cutoverCountLines(
            List<ImportProcessingService.ActivationRow> rows,List<OpeningBalancePosition> positions) {
        var byIdentity=positions.stream().collect(java.util.stream.Collectors.toMap(
                position->position.locationId()+":"+position.productId()+":"+position.lotId(),position->position));
        if(byIdentity.size()!=rows.size()) conflict();
        return rows.stream().map(row->{
            var position=byIdentity.get(resolvedId(row,"locationId")+":"+resolvedId(row,"productId")+":"+resolvedId(row,"lotId"));
            if(position==null || position.quantity()!=Long.parseLong(row.values().get("quantity"))) conflict();
            return new ImportActivationRepository.CutoverCountLine(row.fileId(),1,row.recordNumber(),position.positionId(),
                    position.locationId(),position.productId(),position.lotId(),position.quantity(),row.values().get("source_reference"));
        }).toList();
    }

    private OrganizationAccess authorize(UUID actor, UUID organization, ImportRun run) {
        if (run.dataset() == ImportDataset.OPENING_STOCK) {
            return access.requireStore(actor, organization, run.storeId(), StoreAction.APPROVE_CUTOVER, true);
        }
        if (run.dataset() == ImportDataset.LOTS || run.dataset() == ImportDataset.DAILY_SALES
                || run.dataset() == ImportDataset.AVAILABILITY) {
            return access.requireStore(actor, organization, run.storeId(), StoreAction.PREPARE_DATA_IMPORT, true);
        }
        return access.requireOrganizationAction(actor, organization, OrganizationAction.MANAGE_DATA_IMPORTS, true);
    }

    private AppliedEntity applyObservation(UUID organization, ImportRun run,
            ImportProcessingService.ActivationRow row, com.stockrescue.dataimports.persistence.ImportProcessingRepository.PreviewManifest manifest) {
        var values = row.values();
        UUID storeId = resolvedId(row, "storeId");
        UUID productId = resolvedId(row, "productId");
        String businessDate = values.get("local_date");
        ObservationKind kind = ObservationKind.valueOf(run.dataset().name());
        String externalId = "observation:" + storeId + ":" + productId + ":" + businessDate;
        var identity = activation.reserveObservation(organization, run.sourceId(), run.dataset(), externalId, run.id(),
                row.fileId(), row.recordNumber(), run.mappingRevision(), manifest.schemaVersion(),
                row.rawSha256(), row.canonicalSha256());
        Long soldQuantity = kind == ObservationKind.DAILY_SALES ? Long.valueOf(values.get("sold_quantity")) : null;
        Boolean inStockFlag = kind == ObservationKind.AVAILABILITY ? Boolean.valueOf(values.get("in_stock_flag")) : null;
        var result = salesHistory.activateImported(organization, run.id(), row.recordNumber(), run.mappingRevision(),
                row.fileId(), run.sourceId(), identity.identityId(), identity.provenanceRevision(), kind, storeId, productId,
                java.time.LocalDate.parse(businessDate), String.valueOf(row.resolution().get("storeTimezone")),
                resolvedLong(row, "storeVersion"), resolvedLong(row, "productVersion"), soldQuantity, inStockFlag,
                values.get("source_reference"));
        return new AppliedEntity("SALES_HISTORY_OBSERVATION", result.observationId(), result.created(), identity);
    }

    private AppliedEntity apply(UUID actor, UUID organization, ImportRun run,
            ImportProcessingService.ActivationRow row, ImportProcessingService.StoreCreationMode storeMode) {
        var values = row.values();
        return switch (run.dataset()) {
            case STORES -> {
                if (storeMode != ImportProcessingService.StoreCreationMode.IMPORT_ONBOARDING) conflict();
                var data = new StoreData(values.get("code"), values.get("name"), values.get("address_line1"),
                        values.get("city"), values.get("postal_code"), values.get("country_code"), values.get("timezone"));
                var result = stores.createImportOnboarding(actor, organization, requestId(run, row, "STORE_CREATE"), data);
                yield new AppliedEntity("STORE", result.view().store().id(), result.created());
            }
            case PRODUCTS -> {
                var data = ProductData.parse(values.get("sku"), values.get("name"), values.get("gtin"),
                        values.get("base_unit"), ProductCategory.valueOf(values.get("category")),
                        TemperatureClass.valueOf(values.get("storage_category")));
                var result = products.createForImport(actor, organization, requestId(run, row, "PRODUCT_CREATE"), data);
                yield new AppliedEntity("PRODUCT", result.view().product().id(), result.created());
            }
            case LOTS -> {
                UUID productId = resolvedId(row, "productId");
                var manufacturer = new EvidenceProvenance(values.get("manufacturer_source"), values.get("manufacturer_reference"));
                var dateProvenance = new EvidenceProvenance(values.get("date_source"), values.get("date_reference"));
                var marking = new DateMarking(values.get("date_label"), DateMarkingType.valueOf(values.get("date_marking_type")),
                        DatePrecision.valueOf(values.get("date_precision")), java.util.Optional.of(dateProvenance), java.util.Optional.empty());
                var data = new LotData(productId, values.get("manufacturer_lot"), LotIdentityState.valueOf(values.get("identity_state")),
                        values.get("manufacturer_identity_key"), manufacturer, Boolean.parseBoolean(values.get("manufacturer_verified")), marking);
                var result = lots.registerForImport(actor, organization, requestId(run, row, "LOT_REGISTER"), run.storeId(), data);
                yield new AppliedEntity("LOT", result.lot().id(), result.created());
            }
            default -> throw new ImportFailure(ImportFailure.Kind.CONFLICT);
        };
    }

    private void registerSourceEvidence(UUID actor, UUID organization, ImportRun run,
            ImportProcessingService.ActivationRow row, UUID lotId) {
        var values = row.values();
        var data = new SourceEvidenceData(run.storeId(), values.get("supplier_name"), values.get("supplier_reference"),
                new EvidenceProvenance(values.get("provenance"), values.get("source_evidence_reference")));
        sourceEvidence.register(actor, organization, lotId, requestId(run, row, "SOURCE_EVIDENCE"), data);
    }

    private ActivationResult result(ImportRun run, ImportActivationRepository.StoredOutcome saved, boolean replay) {
        var outcome = new LinkedHashMap<>(json.readValue(saved.outcomeJson(), new TypeReference<Map<String, Object>>() { }));
        outcome.put("auditEntryId", saved.auditEntryId());
        return new ActivationResult(run.id(), run.dataset(), run.status(), hex(saved.previewDigest()),
                outcome, saved.activatedAt(), replay);
    }

    private static UUID resolvedId(ImportProcessingService.ActivationRow row, String name) {
        Object value = row.resolution().get(name);
        if (!(value instanceof String)) conflict();
        try { return UUID.fromString((String) value); }
        catch (IllegalArgumentException invalid) { throw new ImportFailure(ImportFailure.Kind.CONFLICT); }
    }

    private static long resolvedLong(ImportProcessingService.ActivationRow row, String name) {
        Object value = row.resolution().get(name);
        if (!(value instanceof Number number)) conflict();
        return ((Number) value).longValue();
    }

    private static String resolvedText(ImportProcessingService.ActivationRow row,String name) {
        Object value=row.resolution().get(name);
        if (!(value instanceof String) || ((String) value).isBlank()) conflict();
        return (String) value;
    }

    private static String externalId(ImportDataset dataset, Map<String, String> row) {
        return switch (dataset) {
            case STORES -> row.get("external_store_id");
            case PRODUCTS -> row.get("sku");
            case LOTS -> "lot:" + row.get("sku") + ":" + row.get("manufacturer_lot");
            default -> throw new ImportFailure(ImportFailure.Kind.CONFLICT);
        };
    }

    private static UUID requestId(ImportRun run, ImportProcessingService.ActivationRow row, String action) {
        return deterministicId(run.organizationId(), run.id(), row.recordNumber() + ":" + action);
    }

    private static UUID deterministicId(UUID organization, UUID run, String action) {
        return UUID.nameUUIDFromBytes(("stockrescue-import-v1:" + organization + ":" + run + ":" + action)
                .getBytes(StandardCharsets.US_ASCII));
    }

    private static String hex(byte[] value) { return java.util.HexFormat.of().formatHex(value); }
    private static void conflict() { throw new ImportFailure(ImportFailure.Kind.CONFLICT); }

    private record AppliedEntity(String entityType, UUID entityId, boolean created,
            ImportActivationRepository.IdentityClaim identityClaim) {
        AppliedEntity(String entityType, UUID entityId, boolean created) { this(entityType, entityId, created, null); }
    }
    public record ActivationResult(UUID runId, ImportDataset dataset, ImportRunStatus status, String previewSha256,
            Map<String, Object> outcome, java.time.Instant activatedAt, boolean idempotentReplay) { }
}
