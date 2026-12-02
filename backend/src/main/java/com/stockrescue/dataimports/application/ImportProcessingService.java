package com.stockrescue.dataimports.application;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import io.swagger.v3.oas.annotations.media.Schema;
import com.stockrescue.access.application.AccessPolicy;
import com.stockrescue.access.application.EffectivePermissions.OrganizationAction;
import com.stockrescue.access.application.EffectivePermissions.StoreAction;
import com.stockrescue.access.application.OrganizationAccess;
import com.stockrescue.access.application.OrganizationUnavailableException;
import com.stockrescue.catalog.application.LotService;
import com.stockrescue.catalog.application.ProductService;
import com.stockrescue.catalog.application.FoodSafetyProductClassificationConfirmationService;
import com.stockrescue.catalog.application.FoodSafetyPolicyService;
import com.stockrescue.dataimports.domain.ImportDataset;
import com.stockrescue.dataimports.domain.ImportMapping;
import com.stockrescue.dataimports.domain.ImportRun;
import com.stockrescue.dataimports.domain.ImportRunStatus;
import com.stockrescue.dataimports.domain.ImportTemplate;
import com.stockrescue.dataimports.persistence.ImportProcessingRepository;
import com.stockrescue.dataimports.persistence.ImportProcessingRepository.IssueView;
import com.stockrescue.dataimports.persistence.ImportProcessingRepository.MappingDetail;
import com.stockrescue.dataimports.persistence.ImportProcessingRepository.NewIssue;
import com.stockrescue.dataimports.persistence.ImportProcessingRepository.PreviewManifest;
import com.stockrescue.dataimports.persistence.ImportProcessingRepository.PreviewRow;
import com.stockrescue.dataimports.persistence.ImportRunRepository;
import com.stockrescue.dataimports.persistence.ImportStagingRepository;
import com.stockrescue.dataimports.persistence.ImportStagingRepository.StagedRowView;
import com.stockrescue.platform.audit.AuditWriter;
import com.stockrescue.saleshistory.persistence.SalesHistoryRepository;
import com.stockrescue.stores.application.StorageLocationService;
import com.stockrescue.stores.application.StoreService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** Server-authoritative mapping, final validation, dry-run and exact-preview confirmation. */
@Service
public class ImportProcessingService {
    private static final Duration OPENING_COUNT_MAX_AGE = Duration.ofHours(24);
    private static final int PAGE_SIZE = 100;
    private static final int WRITE_PAGE_SIZE = 500;
    private static final int MAX_ISSUES = 200_000;
    private final AccessPolicy access;
    private final ImportRunRepository runs;
    private final ImportStagingRepository staging;
    private final ImportProcessingRepository processing;
    private final ProductService products;
    private final LotService lots;
    private final StoreService stores;
    private final ImportCapacityPolicy capacity;
    private final ImportRunActionPolicy actions;
    private final StorageLocationService locations;
    private final FoodSafetyProductClassificationConfirmationService classifications;
    private final FoodSafetyPolicyService policies;
    private final SalesHistoryRepository salesHistory;
    private final AuditWriter audit;
    private final DataImportMetrics metrics;
    private final ObjectMapper json;
    private final Clock clock;
    private final long timeoutSeconds;
    private final ImportRowCanonicalizer canonicalizer = new ImportRowCanonicalizer();

    public ImportProcessingService(AccessPolicy access, ImportRunRepository runs, ImportStagingRepository staging,
            ImportProcessingRepository processing, ProductService products, LotService lots, StoreService stores,
            StorageLocationService locations, FoodSafetyProductClassificationConfirmationService classifications,
            FoodSafetyPolicyService policies, SalesHistoryRepository salesHistory, AuditWriter audit, ObjectMapper json, Clock clock,
            DataImportMetrics metrics, ImportCapacityPolicy capacity, ImportRunActionPolicy actions,
            @Value("${stockrescue.data-import.processing.timeout-seconds:80}") long timeoutSeconds) {
        this.access = access; this.runs = runs; this.staging = staging; this.processing = processing;
        this.products = products; this.lots = lots; this.stores = stores; this.locations = locations;
        this.capacity = capacity;
        this.actions = actions;
        this.classifications = classifications;
        this.policies = policies;
        this.salesHistory = salesHistory;
        this.audit = audit; this.json = json; this.clock = clock; this.metrics = metrics;
        this.timeoutSeconds = Math.max(1, Math.min(80, timeoutSeconds));
    }

    @Transactional(readOnly = true)
    public TemplateView template(UUID actor, UUID organization, ImportDataset dataset, int maximumUploadBytes) {
        if (maximumUploadBytes < 1) invalid();
        access.organization(actor, organization);
        var template = ImportTemplate.valueOf(dataset.name());
        var headers = template.fields().stream().map(ImportTemplate.Field::key).toList();
        return new TemplateView(dataset, template.schemaVersion(), template.requiredFields(), template.optionalFields(),
                headers, String.join(",", headers), template.fields().stream()
                        .map(field -> new TemplateFieldView(field.key(), field.kind().name(), field.required(),
                                field.maximumLength())).toList(),
                maximumUploadBytes, CsvImportParser.MAX_RECORDS, capacity.maximumActivationRecords(dataset), CsvImportParser.MAX_COLUMNS,
                CsvImportParser.MAX_FIELD_CODE_POINTS);
    }

    @Transactional(timeout = 30)
    public MappingView saveMapping(UUID actor, UUID organization, UUID runId, MappingRequest request) {
        if (request == null || request.columns() == null) invalid();
        var context = authorize(actor, organization, runId, true);
        actions.require(actor, organization, runId, ImportRunActionPolicy.Action.EDIT_MAPPING);
        var detail = runs.detail(organization, runId).orElseThrow(OrganizationUnavailableException::new);
        var headers = json.readValue(detail.headersJson(), new TypeReference<List<String>>() { });
        var mapping = request.toMapping(headers);
        mapping.validate(context.run().dataset(), headers);
        int nextRevision = Math.incrementExact(context.run().mappingRevision());
        var digest = mappingDigest(mapping);
        var auditId = audit.securityChangeWithId(actor, organization, "data-import-mapping", runId,
                "IMPORT_MAPPING_REVISED", Map.of("mappingRevision", nextRevision, "schemaVersion",
                        ImportTemplate.valueOf(context.run().dataset().name()).schemaVersion(),
                        "mappingSha256", hex(digest)), "Import column mapping saved");
        processing.insertMapping(organization, runId, nextRevision,
                ImportTemplate.valueOf(context.run().dataset().name()).schemaVersion(), mapping, digest,
                actor, context.membership().membershipId(), auditId);
        var next = context.run().mapped(nextRevision);
        runs.transition(next, context.run().version(), 0, 0);
        return new MappingView(runId, nextRevision, ImportTemplate.valueOf(context.run().dataset().name()).schemaVersion(),
                mapping, hex(digest), ImportRunStatus.MAPPED);
    }

    @Transactional(readOnly = true)
    public MappingView getMapping(UUID actor, UUID organization, UUID runId) {
        var context = authorize(actor, organization, runId, false);
        actions.require(actor, organization, runId, ImportRunActionPolicy.Action.READ_MAPPING);
        var run = context.run();
        if (run.mappingRevision() < 1) conflict();
        var detail = mapping(organization, run);
        return new MappingView(runId, run.mappingRevision(), detail.schemaVersion(), detail.mapping(),
                hex(detail.digest()), run.status());
    }

    @Transactional(timeout = 30)
    public AbortView abort(UUID actor, UUID organization, UUID runId) {
        var context = authorize(actor, organization, runId, true);
        var run = context.run();
        if (run.status() == ImportRunStatus.ABORTED) {
            var detail = runs.detail(organization, runId).orElseThrow(OrganizationUnavailableException::new);
            if ("IMPORT_RUN_EXPIRED".equals(detail.failureCode())) {
                throw new ImportFailure(ImportFailure.Kind.RUN_EXPIRED);
            }
            metrics.replayed(DataImportMetrics.RecoveryOperation.ABORT);
            return new AbortView(runId, run.status(), run.version(), true);
        }
        actions.require(actor, organization, runId, ImportRunActionPolicy.Action.ABORT);
        final ImportRun aborted;
        try {
            aborted = run.abort();
        } catch (IllegalStateException invalidTransition) {
            throw new ImportFailure(ImportFailure.Kind.INVALID_TRANSITION);
        }
        audit.securityChangeWithId(actor, organization, "data-import-run", runId, "IMPORT_RUN_ABORTED",
                Map.of("previousStatus", run.status().name(), "version", aborted.version()),
                "Data import run aborted before activation");
        runs.transition(aborted, run.version());
        return new AbortView(runId, aborted.status(), aborted.version(), false);
    }

    @Transactional(timeout = 90, isolation = Isolation.REPEATABLE_READ)
    public ValidationResult validate(UUID actor, UUID organization, UUID runId) {
        var sample = metrics.start();
        boolean succeeded = false;
        try {
            var result = validateImport(actor, organization, runId);
            succeeded = true;
            return result;
        } finally {
            metrics.finish(sample, DataImportMetrics.Operation.VALIDATE, succeeded);
        }
    }

    private ValidationResult validateImport(UUID actor, UUID organization, UUID runId) {
        var context = authorize(actor, organization, runId, true);
        var run = context.run();
        actions.require(actor, organization, runId, ImportRunActionPolicy.Action.VALIDATE);
        if (run.status() != ImportRunStatus.MAPPED || run.mappingRevision() == 0) conflict();
        capacity.requireWithinLimit(run.dataset(), runs.detail(organization, runId).orElseThrow().sourceRecordCount());
        var mapping = mapping(organization, run);
        var file = staging.file(organization, runId).orElseThrow(OrganizationUnavailableException::new);
        if (!file.retained()) conflict();
        var validating = run.validating();
        runs.transition(validating, run.version(), 0, 0);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        var resolver = resolver(actor, organization, run.sourceId(), run.storeId());
        var seen = new HashMap<String, Integer>();
        var duplicateFirstRows = new HashSet<Integer>();
        var issues = new ArrayList<NewIssue>(WRITE_PAGE_SIZE);
        int warnings = 0, blocking = 0, processed = 0, after = 0;
        while (true) {
            checkDeadline(deadline);
            var page = staging.pageAfter(organization, runId, after, PAGE_SIZE);
            if (page.isEmpty()) break;
            for (var row : page) {
                checkDeadline(deadline);
                after = row.recordNumber(); processed++;
                var evaluated = evaluate(run, mapping, row, resolver);
                for (var issue : evaluated.issues()) {
                    issues.add(issue(organization, runId, validating.validationRevision(), file.id(), row.recordNumber(), issue));
                    if ("WARNING".equals(issue.severity())) warnings++; else blocking++;
                }
                String identity = logicalIdentity(run.dataset(), evaluated.values(), evaluated.resolution().evidence());
                if (identity != null) {
                    var prior = seen.putIfAbsent(identity, row.recordNumber());
                    if (prior != null) {
                        var duplicate = new ImportRowCanonicalizer.Issue(identityField(run.dataset()),
                                "DUPLICATE_LOGICAL_ROW", "Another row in this source has the same business identity.", "ERROR");
                        if (duplicateFirstRows.add(prior)) {
                            issues.add(issue(organization, runId, validating.validationRevision(), file.id(), prior, duplicate));
                            blocking++;
                        }
                        issues.add(issue(organization, runId, validating.validationRevision(), file.id(), row.recordNumber(), duplicate));
                        blocking++;
                    }
                }
                if (issues.size() >= WRITE_PAGE_SIZE) flushIssues(organization, runId, validating.validationRevision(), file.id(), issues);
                if (warnings + blocking > MAX_ISSUES || warnings > 100_000 || blocking > 100_000)
                    throw new ImportFailure(ImportFailure.Kind.VALIDATION_LIMIT);
            }
        }
        flushIssues(organization, runId, validating.validationRevision(), file.id(), issues);
        if (processed != runs.detail(organization, runId).orElseThrow().sourceRecordCount()) conflict();
        var next = validating.validationCompleted(warnings > 0 || blocking > 0);
        runs.transition(next, validating.version(), warnings, blocking);
        audit.securityChange(actor, organization, "data-import-run", runId, "IMPORT_VALIDATION_COMPLETED",
                Map.of("mappingRevision", next.mappingRevision(), "validationRevision", next.validationRevision(), "warningCount", warnings,
                        "blockingCount", blocking), "Import validation completed");
        return new ValidationResult(runId, next.validationRevision(), next.status(), warnings, blocking,
                blocking == 0, processed);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public IssuePage issues(UUID actor, UUID organization, UUID runId, int validationRevision, UUID afterId, int limit,
            String code, String severity, Integer recordNumber, String fieldKey) {
        if (validationRevision < 1 || validationRevision > 1000 || limit < 1 || limit > 500) invalid();
        validateIssueFilters(code, severity, recordNumber, fieldKey);
        var context = authorize(actor, organization, runId, false);
        var run = context.run();
        actions.require(actor, organization, runId, ImportRunActionPolicy.Action.READ_ISSUES);
        if (run.validationRevision() != validationRevision) conflict();
        var detail = runs.detail(organization, runId).orElseThrow(OrganizationUnavailableException::new);
        if (recordNumber != null && recordNumber > detail.sourceRecordCount()) invalid();
        var page = processing.issuePage(organization, runId, validationRevision, afterId, limit + 1,
                code, severity, recordNumber, fieldKey);
        var visible = page.stream().limit(limit).toList();
        return new IssuePage(runId, validationRevision, detail.warningCount(), detail.blockingCount(), visible,
                page.size() > limit, page.size() > limit ? visible.getLast().id() : null);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public IssueReport issueReport(UUID actor, UUID organization, UUID runId, int validationRevision, UUID afterId, int limit,
            String code, String severity, Integer recordNumber, String fieldKey) {
        if (validationRevision < 1 || validationRevision > 1000 || limit < 1 || limit > 500) invalid();
        actions.require(actor, organization, runId, ImportRunActionPolicy.Action.DOWNLOAD_ISSUE_REPORT);
        var page = issues(actor, organization, runId, validationRevision, afterId, limit,
                code, severity, recordNumber, fieldKey);
        var output = new StringBuilder("record_number,column,severity,code,message\r\n");
        for (var issue : page.items()) {
            output.append(issue.recordNumber()).append(',').append(csv(issue.fieldKey())).append(',')
                    .append(csv(issue.severity())).append(',').append(csv(issue.code())).append(',')
                    .append(csv(issue.safeMessage())).append("\r\n");
        }
        return new IssueReport(output.toString().getBytes(StandardCharsets.UTF_8), page.hasMore(), page.nextAfterIssueId());
    }

    @Transactional(timeout = 90, isolation = Isolation.REPEATABLE_READ)
    public PreviewView createPreview(UUID actor, UUID organization, UUID runId, PreviewRequest request) {
        var context = authorize(actor, organization, runId, true);
        var run = context.run();
        actions.require(actor, organization, runId, ImportRunActionPolicy.Action.CREATE_PREVIEW);
        var detail = runs.detail(organization, runId).orElseThrow(OrganizationUnavailableException::new);
        capacity.requireWithinLimit(run.dataset(), detail.sourceRecordCount());
        if ((run.status() != ImportRunStatus.VALIDATED && run.status() != ImportRunStatus.VALIDATED_WITH_WARNINGS)
                || detail.blockingCount() > 0 || run.mappingRevision() == 0) conflict();
        OpeningPreviewEvidence openingEvidence = openingEvidence(actor, run, request);
        StoreCreationMode storeMode = storeCreationMode(run, request == null ? null : request.storeCreationMode());
        var built = buildPreview(actor, organization, run, openingEvidence, storeMode, false);
        var auditId = audit.securityChangeWithId(actor, organization, "data-import-preview", runId,
                "IMPORT_PREVIEW_CREATED", Map.of("mappingRevision", run.mappingRevision(),
                        "validationRevision", run.validationRevision(), "previewSha256", hex(built.manifest().previewDigest()),
                        "normalizedSha256", hex(built.manifest().normalizedFingerprint()),
                        "recordCount", built.manifest().recordCount()), "Import dry-run preview created");
        processing.insertPreview(built.manifest(), organization, runId, actor, context.membership().membershipId(), auditId);
        for (int start = 0; start < built.rows().size(); start += WRITE_PAGE_SIZE) {
            processing.insertPreviewRows(organization, runId, built.manifest(),
                    built.rows().subList(start, Math.min(start + WRITE_PAGE_SIZE, built.rows().size())));
        }
        var previewed = run.previewed(built.manifest().previewDigest());
        runs.transition(previewed, run.version());
        if (openingEvidence != null) {
            long physicalUnits;
            try { physicalUnits = built.quantityTotal().longValueExact(); }
            catch (ArithmeticException overflow) { throw new ImportFailure(ImportFailure.Kind.VALIDATION_LIMIT); }
            byte[] scopeDigest = openingScopeDigest(run, built, openingEvidence);
            processing.insertOpeningManifest(organization, runId, run.storeId(),
                    processing.nextOpeningManifestRevision(organization, runId), run.mappingRevision(),
                    built.manifest().previewDigest(), scopeDigest, built.manifest().recordCount(), physicalUnits,
                    openingEvidence.sourceDocumentType(), openingEvidence.sourceDocumentReference(),
                    openingEvidence.storeTimezone(), openingEvidence.completePhysicalScope(),
                    context.membership().membershipId(), actor, openingEvidence.cutoverAt().toInstant());
        }
        return previewView(built.manifest(), runId, previewed.status());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PreviewPage preview(UUID actor, UUID organization, UUID runId, int mappingRevision,
            int validationRevision, int afterRecordNumber, int limit) {
        if (mappingRevision < 1 || mappingRevision > 1000 || validationRevision < 1 || validationRevision > 1000
                || afterRecordNumber < 0 || afterRecordNumber > 100000 || limit < 1 || limit > 100) invalid();
        var context = authorize(actor, organization, runId, false);
        var run = context.run();
        actions.require(actor, organization, runId, ImportRunActionPolicy.Action.READ_PREVIEW);
        if (run.mappingRevision() != mappingRevision || run.validationRevision() != validationRevision
                || !run.status().exposesCurrentPreview()) conflict();
        var manifest = processing.preview(organization, runId, run.previewDigest()).orElseThrow(OrganizationUnavailableException::new);
        if (manifest.mappingRevision() != mappingRevision || manifest.validationRevision() != validationRevision) conflict();
        if (!processing.previewPayloadRetained(organization, runId, manifest.id(), manifest.recordCount())) stalePreview();
        var rows = processing.previewRowPage(organization, runId, manifest.id(), mappingRevision, validationRevision,
                afterRecordNumber, limit + 1);
        var visible = rows.stream().limit(limit).toList();
        var sourceRows = staging.pageAfter(organization, runId, afterRecordNumber, limit + 1);
        var sourceByRecord = new HashMap<Integer, Map<String, String>>();
        for (var source : sourceRows) sourceByRecord.put(source.recordNumber(), parseSource(source));
        var mapping = mapping(organization, run);
        var items = visible.stream().map(row -> new PreviewRowView(row.recordNumber(),
                canonicalValues(sourceByRecord.get(row.recordNumber()), mapping.mapping(), run.dataset()), row.planAction(),
                json.readValue(row.resolutionJson(), new TypeReference<Map<String, Object>>() { }),
                hex(row.canonicalSha256()))).toList();
        return new PreviewPage(manifest.id(), runId, mappingRevision, validationRevision, hex(manifest.previewDigest()),
                items, rows.size() > limit, items.isEmpty() ? afterRecordNumber : items.getLast().recordNumber(),
                manifest.recordCount(), manifest.createCount(), manifest.reuseCount(), manifest.warningCount(),
                hex(manifest.normalizedFingerprint()), manifest.manifestJson());
    }

    @Transactional(timeout = 90, isolation = Isolation.REPEATABLE_READ)
    public ConfirmationView confirmPreview(UUID actor, UUID organization, UUID runId, ConfirmationRequest request) {
        if (request == null || request.previewSha256() == null) invalid();
        byte[] supplied;
        try { supplied = HexFormat.of().parseHex(request.previewSha256()); }
        catch (IllegalArgumentException malformed) { throw new ImportFailure(ImportFailure.Kind.INVALID_INPUT); }
        if (supplied.length != 32) invalid();
        var context = authorize(actor, organization, runId, true);
        var run = context.run();
        if (run.status() != ImportRunStatus.PREVIEWED && run.status() != ImportRunStatus.READY_TO_COMMIT) {
            throw new ImportFailure(ImportFailure.Kind.INVALID_TRANSITION);
        }
        if (!MessageDigest.isEqual(run.previewDigest(), supplied)) stalePreview();
        var manifest = processing.preview(organization, runId, supplied).orElseThrow(OrganizationUnavailableException::new);
        var previous = processing.confirmation(organization, runId, manifest.id());
        OpeningPreviewEvidence openingEvidence = run.dataset() == ImportDataset.OPENING_STOCK
                ? processing.openingManifest(organization, runId, supplied)
                    .map(value -> openingEvidence(actor, run, value))
                    .orElseThrow(OrganizationUnavailableException::new)
                : null;
        StoreCreationMode storeMode = storeCreationMode(run, request.storeCreationMode());
        var recomputed = buildPreview(actor, organization, run, openingEvidence, storeMode, false);
        if (!MessageDigest.isEqual(recomputed.manifest().previewDigest(), manifest.previewDigest())
                || !MessageDigest.isEqual(recomputed.manifest().normalizedFingerprint(), manifest.normalizedFingerprint())) stalePreview();
        if (previous.isPresent()) {
            var confirmed = previous.orElseThrow();
            if (confirmed.acknowledgedWarnings() != request.acknowledgeWarnings()
                    || !MessageDigest.isEqual(confirmed.previewDigest(), supplied)) conflict();
            return new ConfirmationView(runId, manifest.id(), hex(supplied), confirmed.mappingRevision(),
                    confirmed.acknowledgedWarnings(), run.status(), confirmed.confirmedAt(), true);
        }
        actions.require(actor, organization, runId, ImportRunActionPolicy.Action.CONFIRM_PREVIEW);
        if (run.status() == ImportRunStatus.READY_TO_COMMIT) conflict();

        if (manifest.warningCount() > 0 && !request.acknowledgeWarnings()) invalid();
        var auditId = audit.securityChangeWithId(actor, organization, "data-import-preview", runId,
                "IMPORT_PREVIEW_CONFIRMED", Map.of("mappingRevision", manifest.mappingRevision(),
                        "previewSha256", hex(supplied), "warningsAcknowledged", request.acknowledgeWarnings()),
                "Exact import preview reviewed");
        processing.insertConfirmation(organization, runId, manifest, request.acknowledgeWarnings(), actor,
                context.membership().membershipId(), auditId);
        ImportRun next = run;
        if (run.dataset() != ImportDataset.OPENING_STOCK) {
            next = run.readyToCommit(supplied);
            runs.transition(next, run.version());
        }
        var saved = processing.confirmation(organization, runId, manifest.id()).orElseThrow(OrganizationUnavailableException::new);
        return new ConfirmationView(runId, manifest.id(), hex(supplied), manifest.mappingRevision(),
                request.acknowledgeWarnings(), next.status(), saved.confirmedAt(), false);
    }

    private OpeningPreviewEvidence openingEvidence(UUID actor, ImportRun run, PreviewRequest request) {
        if (run.dataset() != ImportDataset.OPENING_STOCK) {
            if (request != null && request.openingCountEvidence() != null) invalid();
            return null;
        }
        if (request == null || request.openingCountEvidence() == null || run.storeId() == null) invalid();
        var evidence = request.openingCountEvidence();
        String documentType = evidence.sourceDocumentType() == null ? null : evidence.sourceDocumentType().strip();
        String documentReference = evidence.sourceDocumentReference() == null ? null : evidence.sourceDocumentReference().strip();
        OffsetDateTime cutoverAt;
        try { cutoverAt = evidence.cutoverAt() == null ? null : OffsetDateTime.parse(evidence.cutoverAt()); }
        catch (java.time.format.DateTimeParseException malformed) { throw new ImportFailure(ImportFailure.Kind.INVALID_INPUT); }
        if (documentType == null || documentType.isBlank() || documentType.length() > 32
                || documentType.codePoints().anyMatch(Character::isISOControl)
                || documentReference == null || documentReference.isBlank() || documentReference.length() > 200
                || documentReference.codePoints().anyMatch(Character::isISOControl) || cutoverAt == null
                || !evidence.completePhysicalScope()) invalid();
        var store = stores.detail(actor, run.organizationId(), run.storeId()).store();
        var timezone = store.data().zoneId();
        validateOpeningEvidence(actor, run, timezone, cutoverAt, evidence.completePhysicalScope());
        return new OpeningPreviewEvidence(documentType, documentReference, cutoverAt, timezone,
                evidence.completePhysicalScope());
    }

    private void validateOpeningEvidence(UUID actor, ImportRun run, String timezone, OffsetDateTime cutoverAt,
            boolean completePhysicalScope) {
        if (run.storeId() == null || timezone == null || cutoverAt == null || !completePhysicalScope) invalid();
        var store = stores.detail(actor, run.organizationId(), run.storeId()).store();
        if (!store.active() || !store.importOnboarding() || store.physicalConfigurationRequired()
                || !store.data().zoneId().equals(timezone)) conflict();
        var now = clock.instant();
        var cutoverInstant = cutoverAt.toInstant();
        var zone = ZoneId.of(timezone);
        if (cutoverInstant.isAfter(now) || cutoverInstant.isBefore(now.minus(OPENING_COUNT_MAX_AGE))
                || !cutoverInstant.atZone(zone).getOffset().equals(cutoverAt.getOffset())) invalid();
    }

    private OpeningPreviewEvidence openingEvidence(UUID actor, ImportRun run,
            ImportProcessingRepository.OpeningManifest manifest) {
        var cutoverAt = manifest.cutoverAt().atZone(ZoneId.of(manifest.storeTimezone())).toOffsetDateTime();
        validateOpeningEvidence(actor, run, manifest.storeTimezone(), cutoverAt, manifest.completePhysicalScope());
        return new OpeningPreviewEvidence(manifest.sourceDocumentType(), manifest.sourceDocumentReference(), cutoverAt,
                manifest.storeTimezone(), manifest.completePhysicalScope());
    }

    OpeningPreviewCheck revalidateOpeningPreview(UUID actor, UUID organization, ImportRun run) {
        if (run.dataset() != ImportDataset.OPENING_STOCK || run.status() != ImportRunStatus.PREVIEWED) conflict();
        var preview = processing.preview(organization, run.id(), run.previewDigest())
                .orElseThrow(OrganizationUnavailableException::new);
        var confirmation = processing.confirmation(organization, run.id(), preview.id())
                .orElseThrow(OrganizationUnavailableException::new);
        if (!MessageDigest.isEqual(confirmation.previewDigest(), preview.previewDigest())
                || confirmation.mappingRevision() != run.mappingRevision()) conflict();
        var countManifest = processing.openingManifest(organization, run.id(), run.previewDigest())
                .orElseThrow(OrganizationUnavailableException::new);
        var evidence = openingEvidence(actor, run, countManifest);
        var recomputed = buildPreview(actor, organization, run, evidence, null, false);
        if (!MessageDigest.isEqual(recomputed.manifest().previewDigest(), preview.previewDigest())
                || !MessageDigest.isEqual(recomputed.manifest().normalizedFingerprint(), preview.normalizedFingerprint())
                || countManifest.declaredPositionCount() != preview.recordCount()
                || countManifest.declaredPositionCount() != recomputed.activationRows().size()
                || !recomputed.quantityTotal().equals(BigInteger.valueOf(countManifest.declaredPhysicalUnits()))
                || !MessageDigest.isEqual(countManifest.previewDigest(), preview.previewDigest())
                || !MessageDigest.isEqual(countManifest.scopeDigest(), openingScopeDigest(run, recomputed, evidence))) conflict();
        return new OpeningPreviewCheck(preview, countManifest, confirmation);
    }

    private static byte[] openingScopeDigest(ImportRun run, BuiltPreview built, OpeningPreviewEvidence evidence) {
        return framedDigest("opening-scope-v1", run.organizationId().toString(), run.storeId().toString(),
                hex(built.manifest().normalizedFingerprint()), Integer.toString(built.manifest().recordCount()),
                built.quantityTotal().toString(), evidence.sourceDocumentType(), evidence.sourceDocumentReference(),
                evidence.cutoverAt().toInstant().toString(), evidence.storeTimezone(),
                Boolean.toString(evidence.completePhysicalScope()));
    }

    private BuiltPreview buildPreview(UUID actor, UUID organization, ImportRun run, OpeningPreviewEvidence openingEvidence,
            StoreCreationMode storeMode, boolean lockLotIdentities) {
        var mapping = mapping(organization, run);
        var file = staging.file(organization, run.id()).orElseThrow(OrganizationUnavailableException::new);
        if (!file.retained()) conflict();
        var resolver = resolver(actor, organization, run.sourceId(), run.storeId());
        if (lockLotIdentities) {
            lockProductIdentityScopes(actor,organization,run,mapping);
            lockLotIdentityScopes(run, mapping, resolver);
        }
        var rows = new ArrayList<PreviewRow>();
        var activationRows = new ArrayList<ActivationRow>();
        var rowHashes = new ArrayList<String>();
        var resolutionHashes = new ArrayList<String>();
        var seen = new java.util.HashSet<String>();
        var warningCodes = new TreeMap<String, Integer>();
        int creates = 0, reuses = 0, observations = 0, openingBalances = 0, after = 0, processed = 0;
        BigInteger quantityTotal = BigInteger.ZERO;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (true) {
            checkDeadline(deadline);
            var page = staging.pageAfter(organization, run.id(), after, PAGE_SIZE);
            if (page.isEmpty()) break;
            for (var source : page) {
                checkDeadline(deadline);
                after = source.recordNumber(); processed++;
                var evaluated = evaluate(run, mapping, source, resolver);
                if (evaluated.issues().stream().anyMatch(issue -> "ERROR".equals(issue.severity()))) conflict();
                if (openingEvidence != null) {
                    String resolvedStore = String.valueOf(evaluated.resolution().evidence().get("storeId"));
                    String resolvedTimezone = String.valueOf(evaluated.resolution().evidence().get("storeTimezone"));
                    var cutoverDate = openingEvidence.cutoverAt().toInstant()
                            .atZone(ZoneId.of(openingEvidence.storeTimezone())).toLocalDate();
                    if (!run.storeId().toString().equals(resolvedStore)
                            || !openingEvidence.storeTimezone().equals(resolvedTimezone)
                            || !cutoverDate.equals(java.time.LocalDate.parse(evaluated.values().get("as_of_date")))) conflict();
                }
                for (var issue : evaluated.issues()) warningCodes.merge(issue.code(), 1, Math::addExact);
                String identity = logicalIdentity(run.dataset(), evaluated.values(), evaluated.resolution().evidence());
                if (identity == null || !seen.add(identity)) conflict();
                byte[] canonicalHash = canonicalHash(evaluated.values());
                byte[] identityHash = digestBytes(identity.getBytes(StandardCharsets.UTF_8));
                rowHashes.add(hex(canonicalHash));
                String resolutionJson = json.writeValueAsString(new TreeMap<>(evaluated.resolution().evidence()));
                byte[] resolutionSha256 = digestBytes(resolutionJson.getBytes(StandardCharsets.UTF_8));
                resolutionHashes.add(hex(canonicalHash) + ":" + evaluated.resolution().planAction() + ":"
                        + hex(resolutionSha256));
                rows.add(new PreviewRow(file.id(), source.recordNumber(), canonicalHash, identityHash,
                        resolutionSha256, evaluated.resolution().planAction(), resolutionJson));
                activationRows.add(new ActivationRow(file.id(), source.recordNumber(), source.rawValuesSha256(),
                        canonicalHash, evaluated.values(), evaluated.resolution().planAction(), evaluated.resolution().evidence()));
                if ("CREATE".equals(evaluated.resolution().planAction())) creates++;
                if ("REUSE".equals(evaluated.resolution().planAction())) reuses++;
                if ("OBSERVE".equals(evaluated.resolution().planAction())) observations++;
                if ("OPENING_BALANCE".equals(evaluated.resolution().planAction())) openingBalances++;
                String quantity = evaluated.values().get(run.dataset() == ImportDataset.DAILY_SALES ? "sold_quantity" : "quantity");
                if (quantity != null) quantityTotal = quantityTotal.add(new BigInteger(quantity));
                if (run.dataset() == ImportDataset.DAILY_SALES
                        && quantityTotal.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) invalid();
            }
        }
        var runDetail = runs.detail(organization, run.id()).orElseThrow();
        if (processed != runDetail.sourceRecordCount()
                || warningCodes.values().stream().mapToInt(Integer::intValue).sum() != runDetail.warningCount()) conflict();
        rowHashes.sort(String::compareTo);
        resolutionHashes.sort(String::compareTo);
        byte[] normalized = normalizedFingerprint(organization, run, mapping, rowHashes);
        var evidenceDigest = newDigest();
        for (String resolutionHash : resolutionHashes) update(evidenceDigest, resolutionHash);
        byte[] resolutionEvidenceSha256 = evidenceDigest.digest();
        byte[] openingScope = openingEvidence == null ? new byte[0]
                : framedDigest(run.storeId().toString(), hex(normalized), Integer.toString(processed), quantityTotal.toString(),
                        openingEvidence.sourceDocumentType(), openingEvidence.sourceDocumentReference(),
                        openingEvidence.cutoverAt().toInstant().toString(), openingEvidence.storeTimezone(),
                        Boolean.toString(openingEvidence.completePhysicalScope()));
        byte[] previewDigest = previewDigest(organization, run, mapping, file.rawSha256(), normalized,
                resolutionEvidenceSha256, framedDigest(hex(openingScope), storeMode == null ? "NOT_APPLICABLE" : storeMode.name()));
        var manifestDoc = new TreeMap<String, Object>();
        manifestDoc.put("sourceRawSha256", hex(file.rawSha256()));
        manifestDoc.put("normalizedSha256", hex(normalized));
        manifestDoc.put("resolutionEvidenceSha256", hex(resolutionEvidenceSha256));
        manifestDoc.put("mappingSha256", hex(mapping.digest()));
        manifestDoc.put("mappingRevision", run.mappingRevision());
        manifestDoc.put("schemaVersion", mapping.schemaVersion());
        manifestDoc.put("validationRevision", run.validationRevision());
        manifestDoc.put("scope", Map.of("sourceId", run.sourceId().toString(), "dataset", run.dataset().name(),
                "storeId", run.storeId() == null ? "organization" : run.storeId().toString()));
        manifestDoc.put("plannedEffects", Map.of("creates", creates, "reuses", reuses,
                "historicalObservations", observations, "openingBalances", openingBalances));
        manifestDoc.put("totals", Map.of("records", processed, "quantityEa", quantityTotal.toString()));
        manifestDoc.put("warningCodes", warningCodes);
        manifestDoc.put("storeCreationMode", storeMode == null ? "NOT_APPLICABLE" : storeMode.name());
        if (openingEvidence != null) {
            manifestDoc.put("openingCountEvidence", Map.of("sourceDocumentType", openingEvidence.sourceDocumentType(),
                    "sourceDocumentReference", openingEvidence.sourceDocumentReference(),
                    "physicalCountedByUserId", actor.toString(), "cutoverAt", openingEvidence.cutoverAt().toInstant().toString(),
                    "storeTimezone", openingEvidence.storeTimezone(),
                    "completePhysicalScope", openingEvidence.completePhysicalScope(),
                    "declaredPositions", processed, "declaredPhysicalUnits", quantityTotal.toString()));
        }
        manifestDoc.put("safetyEvidence", run.dataset() == ImportDataset.OPENING_STOCK
                ? "Lot, product and location identifiers and versions are bound; opening approval must revalidate current safety policy and evidence."
                : "No safety or canonical business state is changed by this preview.");
        var manifest = new PreviewManifest(UUID.randomUUID(), run.mappingRevision(), run.validationRevision(),
                mapping.schemaVersion(), previewDigest, normalized, json.writeValueAsString(manifestDoc), processed,
                creates, reuses, warningCodes.values().stream().mapToInt(Integer::intValue).sum());
        return new BuiltPreview(manifest, List.copyOf(rows), List.copyOf(activationRows), quantityTotal);
    }

    private void lockLotIdentityScopes(ImportRun run, MappingDetail mapping, ImportReferenceResolver resolver) {
        if (run.dataset()!=ImportDataset.LOTS && run.dataset()!=ImportDataset.OPENING_STOCK) return;
        var scopes=new java.util.TreeSet<java.util.Map.Entry<UUID,String>>(
                java.util.Comparator.<java.util.Map.Entry<UUID,String>,UUID>comparing(Map.Entry::getKey)
                        .thenComparing(Map.Entry::getValue));
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(timeoutSeconds);
        int after=0;
        while (true) {
            checkDeadline(deadline);
            var page=staging.pageAfter(run.organizationId(),run.id(),after,PAGE_SIZE);
            if (page.isEmpty()) break;
            for (var source:page) {
                checkDeadline(deadline);
                after=source.recordNumber();
                var canonical=canonicalizer.canonicalize(run.dataset(),mapping.mapping(),parseSource(source));
                if (canonical.issues().stream().anyMatch(issue -> "ERROR".equals(issue.severity()))) continue;
                resolver.lotIdentityScope(run.dataset(),canonical.values())
                        .ifPresent(scope -> scopes.add(Map.entry(scope.productId(),scope.lotCode())));
            }
        }
        var ordered=scopes.stream().map(scope -> new LotService.ImportIdentityScope(scope.getKey(),scope.getValue())).toList();
        resolver.lockLotIdentityScopes(ordered);
    }

    private void lockProductIdentityScopes(UUID actor,UUID organization,ImportRun run,MappingDetail mapping) {
        if(run.dataset()!=ImportDataset.PRODUCTS) return;
        var scopes=new java.util.HashSet<ProductService.ImportIdentityScope>();
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(timeoutSeconds);
        int after=0;
        while(true) {
            checkDeadline(deadline);
            var page=staging.pageAfter(run.organizationId(),run.id(),after,PAGE_SIZE);
            if(page.isEmpty()) break;
            for(var source:page) {
                checkDeadline(deadline);
                after=source.recordNumber();
                var canonical=canonicalizer.canonicalize(run.dataset(),mapping.mapping(),parseSource(source));
                if(canonical.issues().stream().anyMatch(issue -> "ERROR".equals(issue.severity()))) continue;
                scopes.add(new ProductService.ImportIdentityScope(canonical.values().get("sku"),
                        canonical.values().get("gtin")));
            }
        }
        if(!scopes.isEmpty()) products.lockImportIdentityScopes(actor,organization,List.copyOf(scopes));
    }

    ActivationPlan activationPlan(UUID actor, UUID organization, ImportRun run, UUID expectedManifestId,
            UUID expectedCountManifestId, UUID expectedApprovalId) {
        if (run.status() != ImportRunStatus.READY_TO_COMMIT
                || !List.of(ImportDataset.STORES, ImportDataset.PRODUCTS, ImportDataset.LOTS,
                        ImportDataset.OPENING_STOCK, ImportDataset.DAILY_SALES, ImportDataset.AVAILABILITY).contains(run.dataset())) stalePreview();
        var manifest = processing.preview(organization, run.id(), run.previewDigest())
                .orElseThrow(() -> new ImportFailure(ImportFailure.Kind.STALE_PREVIEW));
        if (!manifest.id().equals(expectedManifestId)) stalePreview();
        var confirmation = processing.confirmation(organization, run.id(), manifest.id())
                .orElseThrow(() -> new ImportFailure(ImportFailure.Kind.STALE_PREVIEW));
        if (!MessageDigest.isEqual(confirmation.previewDigest(), run.previewDigest())
                || confirmation.mappingRevision() != run.mappingRevision()
                || manifest.mappingRevision() != run.mappingRevision()
                || manifest.validationRevision() != run.validationRevision()) stalePreview();
        var manifestFields = json.readValue(manifest.manifestJson(), new TypeReference<Map<String, Object>>() { });
        StoreCreationMode storeMode;
        try {
            String rawMode = String.valueOf(manifestFields.get("storeCreationMode"));
            storeMode = "NOT_APPLICABLE".equals(rawMode) ? null : StoreCreationMode.valueOf(rawMode);
        } catch (RuntimeException malformed) { throw new ImportFailure(ImportFailure.Kind.CONFLICT); }
        storeMode = storeCreationMode(run, storeMode);
        OpeningPreviewEvidence openingEvidence = run.dataset() == ImportDataset.OPENING_STOCK
                ? processing.openingManifest(organization, run.id(), run.previewDigest())
                    .map(value -> openingEvidence(actor, run, value))
                    .orElseThrow(() -> new ImportFailure(ImportFailure.Kind.STALE_PREVIEW))
                : null;
        ImportProcessingRepository.OpeningManifest countManifest = run.dataset() == ImportDataset.OPENING_STOCK
                ? processing.openingManifest(organization, run.id(), run.previewDigest())
                    .orElseThrow(() -> new ImportFailure(ImportFailure.Kind.STALE_PREVIEW))
                : null;
        ImportProcessingRepository.CutoverApproval approval = null;
        if (countManifest != null) {
            approval = processing.cutoverApproval(organization, run.id(), run.previewDigest())
                    .orElseThrow(() -> new ImportFailure(ImportFailure.Kind.STALE_PREVIEW));
            if (!countManifest.id().equals(expectedCountManifestId) || !approval.id().equals(expectedApprovalId)) stalePreview();
        }
        BuiltPreview recomputed;
        try { recomputed = buildPreview(actor, organization, run, openingEvidence, storeMode, true); }
        catch (ImportFailure changedCanonicalState) {
            if (changedCanonicalState.kind() == ImportFailure.Kind.CONFLICT) stalePreview();
            throw changedCanonicalState;
        }
        if (!MessageDigest.isEqual(recomputed.manifest().normalizedFingerprint(), manifest.normalizedFingerprint())
                || recomputed.manifest().schemaVersion() != manifest.schemaVersion()) stalePreview();
        if (countManifest != null) {
            if (!approval.confirmed() || !approval.manifestId().equals(countManifest.id())
                    || !MessageDigest.isEqual(approval.previewDigest(), manifest.previewDigest())
                    || !MessageDigest.isEqual(approval.scopeDigest(), countManifest.scopeDigest())
                    || countManifest.declaredPositionCount() != manifest.recordCount()
                    || countManifest.declaredPositionCount() != recomputed.activationRows().size()
                    || !recomputed.quantityTotal().equals(BigInteger.valueOf(countManifest.declaredPhysicalUnits()))
                    || !MessageDigest.isEqual(countManifest.scopeDigest(), openingScopeDigest(run, recomputed, openingEvidence))) stalePreview();
        }
        return new ActivationPlan(manifest, storeMode, recomputed.activationRows(), countManifest, approval,
                MessageDigest.isEqual(recomputed.manifest().previewDigest(), manifest.previewDigest()));
    }

    private StoreCreationMode storeCreationMode(ImportRun run, StoreCreationMode requested) {
        if (run.dataset() == ImportDataset.STORES) {
            if (requested != StoreCreationMode.IMPORT_ONBOARDING) invalid();
            return requested;
        }
        if (requested != null) invalid();
        return null;
    }

    private EvaluatedRow evaluate(ImportRun run, MappingDetail mapping, StagedRowView source,
            ImportReferenceResolver resolver) {
        var canonical = canonicalizer.canonicalize(run.dataset(), mapping.mapping(), parseSource(source));
        var issues = new ArrayList<>(canonical.issues());
        ImportReferenceResolver.Resolution resolution = new ImportReferenceResolver.Resolution(
                planAction(run.dataset()), Map.of(), List.of());
        if (issues.isEmpty()) {
            resolution = resolver.resolve(run.dataset(), canonical.values());
            issues.addAll(resolution.issues());
        }
        return new EvaluatedRow(canonical.values(), resolution, List.copyOf(issues));
    }

    private ImportReferenceResolver resolver(UUID actor, UUID organization, UUID sourceId, UUID storeId) {
        return new ImportReferenceResolver(products, lots, stores, locations, classifications, policies,
                salesHistory, actor, organization, sourceId, storeId, clock);
    }

    private MappingDetail mapping(UUID organization, ImportRun run) {
        return processing.mapping(organization, run.id(), run.mappingRevision()).orElseThrow(OrganizationUnavailableException::new);
    }

    private AccessContext authorize(UUID actor, UUID organization, UUID runId, boolean write) {
        var organizationAccess = access.organization(actor, organization);
        var run = runs.find(organization, runId).orElseThrow(OrganizationUnavailableException::new);
        if (isStoreScoped(run.dataset())) {
            var membership = access.requireStore(actor, organization, run.storeId(),
                    write ? StoreAction.PREPARE_DATA_IMPORT : StoreAction.READ_STORE, write);
            return new AccessContext(run, membership);
        }
        organizationAccess = access.requireOrganizationAction(actor, organization, OrganizationAction.MANAGE_DATA_IMPORTS, write);
        return new AccessContext(run, organizationAccess);
    }

    private static boolean isStoreScoped(ImportDataset dataset) {
        return dataset == ImportDataset.LOTS || dataset == ImportDataset.OPENING_STOCK
                || dataset == ImportDataset.DAILY_SALES || dataset == ImportDataset.AVAILABILITY;
    }

    private static String planAction(ImportDataset dataset) {
        return switch (dataset) {
            case STORES, PRODUCTS, LOTS -> "CREATE";
            case OPENING_STOCK -> "OPENING_BALANCE";
            case DAILY_SALES, AVAILABILITY -> "OBSERVE";
        };
    }

    static String logicalIdentity(ImportDataset dataset, Map<String, String> values, Map<String, Object> evidence) {
        if (dataset == ImportDataset.OPENING_STOCK) {
            Object storeId = evidence.get("storeId");
            Object productId = evidence.get("productId");
            Object lotId = evidence.get("lotId");
            Object locationId = evidence.get("locationId");
            if (!(storeId instanceof String) || !(productId instanceof String)
                    || !(lotId instanceof String) || !(locationId instanceof String)) return null;
            return lengthFramed(List.of((String) storeId, (String) productId, (String) lotId, (String) locationId));
        }
        if (dataset == ImportDataset.DAILY_SALES || dataset == ImportDataset.AVAILABILITY) {
            Object storeId = evidence.get("storeId");
            Object productId = evidence.get("productId");
            if (!(storeId instanceof String) || !(productId instanceof String) || values.get("local_date") == null) return null;
            return lengthFramed(List.of((String) storeId, (String) productId, values.get("local_date")));
        }
        List<String> keys = switch (dataset) {
            case STORES -> List.of("external_store_id");
            case PRODUCTS -> List.of("sku");
            case LOTS -> List.of("sku", "manufacturer_lot", "manufacturer_identity_key");
            case OPENING_STOCK -> throw new IllegalStateException("Opening identity uses resolved canonical references");
            case DAILY_SALES, AVAILABILITY -> throw new IllegalStateException("Historical identity uses resolved canonical references");
        };
        if (keys.stream().filter(key -> !"manufacturer_identity_key".equals(key)).anyMatch(key -> values.get(key) == null)) return null;
        return lengthFramed(keys.stream().map(values::get).toList());
    }

    private static String lengthFramed(List<String> values) {
        var identity=new StringBuilder();
        for (String value:values) {
            if (value==null) identity.append("-1:");
            else identity.append(value.length()).append(':').append(value);
        }
        return identity.toString();
    }

    private static String identityField(ImportDataset dataset) {
        return switch (dataset) {
            case STORES -> "external_store_id";
            case PRODUCTS -> "sku";
            case LOTS -> "manufacturer_lot";
            case OPENING_STOCK -> "storage_location";
            case DAILY_SALES, AVAILABILITY -> "local_date";
        };
    }

    private byte[] normalizedFingerprint(UUID organization, ImportRun run, MappingDetail mapping, List<String> sortedRows) {
        var digest = newDigest();
        update(digest, "data-import-normalized-v1"); update(digest, organization.toString()); update(digest, run.sourceId().toString());
        update(digest, run.dataset().name()); update(digest, run.storeId() == null ? "organization" : run.storeId().toString());
        update(digest, Integer.toString(mapping.schemaVersion()));
        for (String row : sortedRows) update(digest, row);
        return digest.digest();
    }

    private byte[] previewDigest(UUID organization, ImportRun run, MappingDetail mapping, byte[] rawHash, byte[] normalized,
            byte[] resolutionEvidence, byte[] openingScope) {
        var digest = newDigest(); update(digest, "data-import-preview-v1"); update(digest, organization.toString());
        update(digest, run.id().toString()); update(digest, run.sourceId().toString()); update(digest, run.dataset().name());
        update(digest, run.storeId() == null ? "organization" : run.storeId().toString());
        update(digest, Integer.toString(run.mappingRevision())); update(digest, Integer.toString(run.validationRevision()));
        update(digest, Integer.toString(mapping.schemaVersion())); digest.update(mapping.digest()); digest.update(rawHash); digest.update(normalized);
        digest.update(resolutionEvidence);
        digest.update(openingScope);
        return digest.digest();
    }

    private byte[] mappingDigest(ImportMapping mapping) {
        var digest = newDigest(); update(digest, "data-import-mapping-v1");
        new TreeMap<>(mapping.fields()).forEach((target, source) -> { update(digest, target); update(digest, source); });
        mapping.ignoredColumns().stream().sorted().forEach(column -> update(digest, "ignored:" + column));
        update(digest, mapping.dateFormat().name()); update(digest, mapping.quantityFormat().name());
        return digest.digest();
    }

    private byte[] canonicalHash(Map<String, String> values) {
        return digestBytes(json.writeValueAsString(new TreeMap<>(values)).getBytes(StandardCharsets.UTF_8));
    }

    private Map<String, String> canonicalValues(Map<String, String> source, ImportMapping mapping, ImportDataset dataset) {
        return canonicalizer.canonicalize(dataset, mapping, source).values();
    }

    private Map<String, String> parseSource(StagedRowView row) {
        if (row.rawValuesJson() == null) throw new ImportFailure(ImportFailure.Kind.CONFLICT);
        return json.readValue(row.rawValuesJson(), new TypeReference<Map<String, String>>() { });
    }

    private NewIssue issue(UUID organization, UUID run, int revision, UUID file, int record,
            ImportRowCanonicalizer.Issue issue) {
        byte[] digest = framedDigest(run.toString(), Integer.toString(revision), Integer.toString(record),
                issue.field(), issue.severity(), issue.code());
        return new NewIssue(UUID.randomUUID(), record, issue.field(), issue.severity(), issue.code(), issue.message(), digest);
    }

    private void flushIssues(UUID organization, UUID run, int revision, UUID fileId, List<NewIssue> issues) {
        if (!issues.isEmpty()) processing.insertIssues(organization, run, revision, fileId, List.copyOf(issues));
        issues.clear();
    }

    private static byte[] framedDigest(String... values) {
        var digest = newDigest(); for (String value : values) update(digest, value); return digest.digest();
    }
    private static byte[] digestBytes(byte[] value) { return newDigest().digest(value); }
    private static MessageDigest newDigest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 unavailable", impossible); }
    }
    private static void update(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8); digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array()); digest.update(bytes);
    }
    private static String hex(byte[] bytes) { return HexFormat.of().formatHex(bytes); }
    static String csv(String value) {
        if (value == null) value = "";
        int offset = 0;
        while (offset < value.length()) {
            int cp = value.codePointAt(offset);
            if (!Character.isWhitespace(cp) && !Character.isSpaceChar(cp) && !Character.isISOControl(cp)
                    && Character.getType(cp) != Character.FORMAT) break;
            offset += Character.charCount(cp);
        }
        if (offset < value.length() && "=+-@".indexOf(value.charAt(offset)) >= 0) value = "'" + value;
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }
    private static void checkDeadline(long deadline) {
        if (System.nanoTime() > deadline) throw new ImportFailure(ImportFailure.Kind.PROCESSING_TIMEOUT);
    }
    private static void invalid() { throw new ImportFailure(ImportFailure.Kind.INVALID_INPUT); }
    private static void conflict() { throw new ImportFailure(ImportFailure.Kind.CONFLICT); }
    private static void stalePreview() { throw new ImportFailure(ImportFailure.Kind.STALE_PREVIEW); }

    private static void validateIssueFilters(String code, String severity, Integer recordNumber, String fieldKey) {
        if (code != null && !code.matches("[A-Z][A-Z0-9_]{0,79}")
                || severity != null && !List.of("WARNING", "ERROR").contains(severity)
                || recordNumber != null && (recordNumber < 1 || recordNumber > 100_000)
                || fieldKey != null && !fieldKey.matches("[a-z][a-z0-9_]{0,79}")) invalid();
    }

    public record TemplateView(ImportDataset dataset, int schemaVersion, List<String> requiredFields,
            List<String> optionalFields, List<String> headers, String csvHeader, List<TemplateFieldView> fields,
            int maximumUploadBytes, int maximumRecordCount, int maximumDatasetRecordCount,
            int maximumColumnCount, int maximumFieldCodePoints) { }
    public record TemplateFieldView(String key, String kind, boolean required,
            @Schema(description = "Maximum accepted length of the trimmed mapped value, measured as Java String.length UTF-16 code units.", minimum = "1")
            int maximumLength) { }
    public record ColumnMapping(String sourceColumn, String targetField, boolean ignored) { }
    public record MappingRequest(List<ColumnMapping> columns, ImportMapping.DateFormat dateFormat,
            ImportMapping.QuantityFormat quantityFormat) {
        ImportMapping toMapping(List<String> uploadedHeaders) {
            if (columns == null || uploadedHeaders == null) invalid();
            var assigned = new LinkedHashMap<String, String>();
            var ignored = new LinkedHashSet<String>();
            var seenSources = new HashSet<String>();
            for (var column : columns) {
                if (column == null || column.sourceColumn() == null || column.sourceColumn().isBlank()
                        || !uploadedHeaders.contains(column.sourceColumn()) || !seenSources.add(column.sourceColumn())) invalid();
                if (column.ignored()) {
                    if (column.targetField() != null && !column.targetField().isBlank()) invalid();
                    ignored.add(column.sourceColumn());
                } else {
                    if (column.targetField() == null || column.targetField().isBlank()
                            || assigned.putIfAbsent(column.targetField(), column.sourceColumn()) != null) invalid();
                }
            }
            if (!seenSources.equals(new HashSet<>(uploadedHeaders))) invalid();
            return new ImportMapping(assigned, ignored, dateFormat, quantityFormat);
        }
    }
    public record MappingView(UUID runId, int mappingRevision, int schemaVersion, ImportMapping mapping,
            String mappingSha256, ImportRunStatus status) { }
    public record AbortView(UUID runId, ImportRunStatus status, long version, boolean idempotentReplay) { }
    public record ValidationResult(UUID runId, int validationRevision, ImportRunStatus status, int warningCount,
            int blockingCount, boolean canCreatePreview, int validatedRecordCount) { }
    public record IssuePage(UUID runId, int validationRevision, int warningCount, int blockingCount,
            List<IssueView> items, boolean hasMore, UUID nextAfterIssueId) { }
    public record IssueReport(byte[] content, boolean hasMore, UUID nextAfterIssueId) { }
    public enum StoreCreationMode { IMPORT_ONBOARDING }
    public record PreviewRequest(OpeningCountEvidence openingCountEvidence, StoreCreationMode storeCreationMode) { }
    public record OpeningCountEvidence(String sourceDocumentType, String sourceDocumentReference,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED, format = "date-time") String cutoverAt,
            boolean completePhysicalScope) { }
    public record ConfirmationRequest(String previewSha256, boolean acknowledgeWarnings, StoreCreationMode storeCreationMode) { }
    public record ConfirmationView(UUID runId, UUID previewId, String previewSha256, int mappingRevision,
            boolean acknowledgedWarnings, ImportRunStatus status, Instant confirmedAt, boolean idempotentReplay) { }
    public record PreviewRowView(int recordNumber, Map<String, String> canonicalValues, String plannedAction,
            Map<String, Object> resolution, String canonicalSha256) { }
    public record PreviewPage(UUID previewId, UUID runId, int mappingRevision, int validationRevision,
            String previewSha256, List<PreviewRowView> items, boolean hasMore, int nextAfterRecordNumber,
            int recordCount, int createCount, int reuseCount, int warningCount, String normalizedSha256,
            String manifestJson) { }
    public record PreviewView(UUID previewId, UUID runId, int mappingRevision, int validationRevision,
            int schemaVersion, String previewSha256, String normalizedSha256, int recordCount, int createCount,
            int reuseCount, int warningCount, String manifestJson, ImportRunStatus status) { }

    private PreviewView previewView(PreviewManifest manifest, UUID runId, ImportRunStatus status) {
        return new PreviewView(manifest.id(), runId, manifest.mappingRevision(), manifest.validationRevision(),
                manifest.schemaVersion(), hex(manifest.previewDigest()), hex(manifest.normalizedFingerprint()),
                manifest.recordCount(), manifest.createCount(), manifest.reuseCount(), manifest.warningCount(),
                manifest.manifestJson(), status);
    }

    private record AccessContext(ImportRun run, OrganizationAccess membership) { }
    record OpeningPreviewCheck(PreviewManifest preview, ImportProcessingRepository.OpeningManifest countManifest,
            ImportProcessingRepository.Confirmation confirmation) { }
    private record EvaluatedRow(Map<String, String> values, ImportReferenceResolver.Resolution resolution,
            List<ImportRowCanonicalizer.Issue> issues) { }
    private record OpeningPreviewEvidence(String sourceDocumentType, String sourceDocumentReference,
            OffsetDateTime cutoverAt, String storeTimezone, boolean completePhysicalScope) { }
    record ActivationRow(UUID fileId, int recordNumber, byte[] rawSha256, byte[] canonicalSha256,
            Map<String, String> values, String planAction, Map<String, Object> resolution) {
        ActivationRow {
            rawSha256 = rawSha256.clone(); canonicalSha256 = canonicalSha256.clone();
            values = Map.copyOf(values); resolution = Map.copyOf(resolution);
        }
        @Override public byte[] rawSha256() { return rawSha256.clone(); }
        @Override public byte[] canonicalSha256() { return canonicalSha256.clone(); }
    }
    record ActivationPlan(PreviewManifest manifest, StoreCreationMode storeMode, List<ActivationRow> rows,
            ImportProcessingRepository.OpeningManifest countManifest,
            ImportProcessingRepository.CutoverApproval approval, boolean reviewedPreviewCurrent) { }
    private record BuiltPreview(PreviewManifest manifest, List<PreviewRow> rows, List<ActivationRow> activationRows,
            BigInteger quantityTotal) { }
}
