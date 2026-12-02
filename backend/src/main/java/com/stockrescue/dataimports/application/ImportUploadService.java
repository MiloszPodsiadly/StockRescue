package com.stockrescue.dataimports.application;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.stockrescue.access.application.AccessPolicy;
import com.stockrescue.access.application.EffectivePermissions.OrganizationAction;
import com.stockrescue.access.application.EffectivePermissions.StoreAction;
import com.stockrescue.access.application.OrganizationUnavailableException;
import com.stockrescue.access.application.OrganizationAccess;
import com.stockrescue.dataimports.domain.DataImportSource;
import com.stockrescue.dataimports.domain.ImportDataset;
import com.stockrescue.dataimports.domain.ImportRun;
import com.stockrescue.dataimports.domain.ImportRunStatus;
import com.stockrescue.dataimports.persistence.ImportRunRepository;
import com.stockrescue.dataimports.persistence.ImportProcessingRepository;
import com.stockrescue.dataimports.persistence.ImportRunRepository.RunSummary;
import com.stockrescue.dataimports.persistence.ImportSourceRepository;
import com.stockrescue.dataimports.persistence.ImportStagingRepository;
import com.stockrescue.dataimports.persistence.ImportStagingRepository.StagedRow;
import com.stockrescue.dataimports.persistence.ImportStagingRepository.StagedRowView;
import com.stockrescue.platform.audit.AuditWriter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@Service
public class ImportUploadService {
    public static final int HARD_UPLOAD_LIMIT = 20 * 1024 * 1024;
    private static final long ORGANIZATION_RAW_LIMIT = 1_073_741_824L;
    private static final long ORGANIZATION_STAGING_LIMIT = 2_147_483_648L;
    private static final int STAGING_PAGE_SIZE = 500;
    private final AccessPolicy access;
    private final ImportSourceRepository sources;
    private final ImportRunRepository runs;
    private final ImportStagingRepository staging;
    private final ImportProcessingRepository processing;
    private final ImportCapacityPolicy capacity;
    private final ImportRunActionPolicy actions;
    private final AuditWriter audit;
    private final CsvImportParser parser;
    private final DataImportMetrics metrics;
    private final ObjectMapper json;
    private final int uploadLimit;

    public ImportUploadService(AccessPolicy access, ImportSourceRepository sources, ImportRunRepository runs,
            ImportStagingRepository staging, ImportProcessingRepository processing, ImportCapacityPolicy capacity, AuditWriter audit,
            ImportRunActionPolicy actions, CsvImportParser parser, DataImportMetrics metrics, ObjectMapper json,
            @Value("${stockrescue.data-import.upload.max-bytes:20971520}") int configuredUploadLimit) {
        this.access = access;
        this.sources = sources;
        this.runs = runs;
        this.staging = staging;
        this.processing = processing;
        this.capacity = capacity;
        this.actions = actions;
        this.audit = audit;
        this.parser = parser;
        this.metrics = metrics;
        this.json = json;
        this.uploadLimit = Math.max(1, Math.min(HARD_UPLOAD_LIMIT, configuredUploadLimit));
    }

    public int maximumUploadBytes() { return uploadLimit; }

    @Transactional(readOnly = true)
    public void authorizeUpload(UUID actor, UUID organizationId, UUID sourceId, ImportDataset dataset, UUID storeId) {
        var source = authorize(actor, organizationId, sourceId, dataset, storeId, false);
        validateSourceScope(source, storeId);
        actions.requireUpload(actor, organizationId, dataset, storeId);
    }

    @Transactional(timeout = 90)
    public UploadResult upload(UUID actor, UUID organizationId, UUID sourceId, ImportDataset dataset, UUID storeId,
            UUID requestId, String filename, char delimiter, byte[] content) {
        if (requestId == null || content == null || content.length == 0 || content.length > uploadLimit) {
            throw new ImportFailure(content != null && content.length > uploadLimit
                    ? ImportFailure.Kind.TOO_LARGE : ImportFailure.Kind.INVALID_INPUT);
        }
        if (sourceId == null || dataset == null || isStoreScoped(dataset) != (storeId != null)) {
            throw new ImportFailure(ImportFailure.Kind.INVALID_INPUT);
        }
        validateFilename(filename);
        if (delimiter != ',' && delimiter != ';') throw new ImportFailure(ImportFailure.Kind.INVALID_INPUT);
        var member = authorizeMembership(actor, organizationId, dataset, storeId, true);
        actions.requireUpload(actor, organizationId, dataset, storeId);
        var source = sources.find(organizationId, sourceId).orElseThrow(OrganizationUnavailableException::new);
        validateSourceScope(source, storeId);

        long processingDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(80);
        byte[] fileHash = sha256(content);
        byte[] requestDigest = requestDigest(sourceId, dataset, storeId, filename, delimiter, fileHash);
        runs.lockUploadRequest(organizationId, actor, requestId);
        var previous = runs.uploadReplay(organizationId, actor, requestId);
        if (previous.isPresent()) {
            if (!MessageDigest.isEqual(previous.orElseThrow().requestDigest(), requestDigest)) {
                throw new ImportFailure(ImportFailure.Kind.CONFLICT);
            }
            metrics.replayed(DataImportMetrics.RecoveryOperation.UPLOAD);
            return new UploadResult(detail(actor, organizationId, previous.orElseThrow().runId(), false), true);
        }

        var usage = staging.lockOrganizationStorage(organizationId);
        if (usage.rawBytes() + content.length > ORGANIZATION_RAW_LIMIT) {
            throw new ImportFailure(ImportFailure.Kind.QUOTA_EXCEEDED);
        }

        var structuralScan = parseTimed(content, delimiter, processingDeadline, (record, line, values) -> { });
        capacity.requireWithinLimit(dataset, structuralScan.recordCount());
        UUID runId = UUID.randomUUID();
        UUID fileId = UUID.randomUUID();
        var run = ImportRun.uploaded(organizationId, runId, sourceId, storeId, dataset);
        UUID auditId = audit.securityChangeWithId(actor, organizationId, "data-import-run", runId, "IMPORT_RUN_CREATED",
                Map.of("sourceId", sourceId, "datasetType", dataset.name(), "storeId", storeId == null ? "organization" : storeId,
                        "byteSize", content.length, "fileId", fileId), "Upload source data");
        runs.create(run, actor, member.membershipId(), auditId, requestId, requestDigest);
        staging.insertFile(organizationId, runId, fileId, filename, content, fileHash);

        var scanned = run.scanned();
        runs.completeScan(scanned, run.version(), structuralScan.headers(), delimiter, structuralScan.recordCount());
        long[] stagedBytes = {usage.stagedBytes()};
        var page = new ArrayList<StagedRow>(STAGING_PAGE_SIZE);
        var parsedAgain = parseTimed(content, delimiter, processingDeadline, (recordNumber, physicalLine, values) -> {
            var cells = new LinkedHashMap<String, String>(values.size());
            for (int index = 0; index < values.size(); index++) cells.put(structuralScan.headers().get(index), values.get(index));
            String rowJson = json.writeValueAsString(cells);
            page.add(new StagedRow(recordNumber, rowJson, logicalRowHash(values)));
            if (page.size() == STAGING_PAGE_SIZE) {
                stagedBytes[0] = insertPage(organizationId, runId, fileId, page, stagedBytes[0]);
                page.clear();
            }
        });
        if (!parsedAgain.equals(structuralScan)) throw new IllegalStateException("CSV structural scan changed during atomic upload");
        if (!page.isEmpty()) insertPage(organizationId, runId, fileId, page, stagedBytes[0]);
        return new UploadResult(detail(actor, organizationId, runId, true), false);
    }

    private CsvImportParser.ScanResult parseTimed(byte[] content, char delimiter, long deadline,
            CsvImportParser.RowConsumer consumer) {
        var sample = metrics.start();
        boolean succeeded = false;
        try {
            var result = parser.parse(content, delimiter, deadline, consumer);
            succeeded = true;
            return result;
        } finally {
            metrics.finish(sample, DataImportMetrics.Operation.PARSE, succeeded);
        }
    }

    @Transactional(readOnly = true)
    public RunView inspect(UUID actor, UUID organizationId, UUID runId, int afterRecordNumber, int limit) {
        if (afterRecordNumber < 0 || afterRecordNumber > CsvImportParser.MAX_RECORDS || limit < 1 || limit > 100) {
            throw new ImportFailure(ImportFailure.Kind.INVALID_INPUT);
        }
        var run = runs.detail(organizationId, runId).orElseThrow(OrganizationUnavailableException::new);
        authorize(actor, organizationId, run.sourceId(), run.dataset(), run.storeId(), false);
        var allowedActions = actions.allowed(actor, organizationId, runId);
        var full = detail(actor, organizationId, runId, false);
        var canReadRows = allowedActions.contains(ImportRunActionPolicy.Action.READ_RAW_ROWS);
        List<StagedRowView> rows = canReadRows
                ? staging.pageAfter(organizationId, runId, afterRecordNumber, limit + 1) : List.of();
        var visible = rows.stream().limit(limit).map(row -> new StagedRowResponse(row.recordNumber(),
                row.rawValuesJson() == null ? Map.of() : json.readValue(row.rawValuesJson(), new TypeReference<Map<String, String>>() { }),
                java.util.HexFormat.of().formatHex(row.rawValuesSha256()))).toList();
        int next = visible.isEmpty() ? afterRecordNumber : visible.getLast().recordNumber();
        return new RunView(full.runId(), full.sourceId(), full.dataset(), full.storeId(), full.status(), full.version(),
                full.warningCount(), full.blockingCount(),
                full.createdAt(), full.updatedAt(), full.fileName(), full.fileSize(), full.fileRetained(),
                full.headers(), full.delimiter(), full.sourceRecordCount(), visible, rows.size() > limit,
                rows.size() > limit ? next : null, full.failureCode(), full.mappingRevision(), full.validationRevision(),
                full.previewSha256(), full.reconciliationRunId(), full.retryStatus(), full.previewConfirmed(),
                full.previewManifestId(), full.countManifestId(), full.approvalId(), full.duplicateOfRunId(), allowedActions);
    }

    @Transactional(readOnly = true)
    public RunView runView(UUID actor, UUID organizationId, UUID runId) {
        return inspect(actor, organizationId, runId, 0, 100);
    }

    @Transactional(readOnly = true)
    public RunPage list(UUID actor, UUID organizationId, ImportDataset dataset, ImportRunStatus status,
            UUID sourceId, UUID storeId, int offset, int limit) {
        if (offset < 0 || offset > 10000 || limit < 1 || limit > 100) throw new ImportFailure(ImportFailure.Kind.INVALID_INPUT);
        var permissions = access.permissions(actor, organizationId);
        boolean manageOrganizationImports = permissions.organizationActions().contains(OrganizationAction.MANAGE_DATA_IMPORTS);
        var rows = runs.page(organizationId, dataset, status, sourceId, storeId, offset, limit,
                manageOrganizationImports, permissions.storeGrants());
        return new RunPage(rows.stream().limit(limit).toList(), rows.size() > limit);
    }

    private long insertPage(UUID org, UUID run, UUID file, List<StagedRow> page, long stagedBytes) {
        long pageBytes = staging.measureJsonbBytes(page);
        if (stagedBytes + pageBytes > ORGANIZATION_STAGING_LIMIT) {
            throw new ImportFailure(ImportFailure.Kind.QUOTA_EXCEEDED);
        }
        staging.insertRows(org, run, file, List.copyOf(page));
        return stagedBytes + pageBytes;
    }

    private RunView detail(UUID actor, UUID organizationId, UUID runId, boolean includeRows) {
        var run = runs.detail(organizationId, runId).orElseThrow(OrganizationUnavailableException::new);
        var file = staging.file(organizationId, runId).orElseThrow(OrganizationUnavailableException::new);
        List<String> headers = json.readValue(run.headersJson(), new TypeReference<List<String>>() { });
        var allowedActions = actions.allowed(actor, organizationId, runId);
        var samples = includeRows && allowedActions.contains(ImportRunActionPolicy.Action.READ_RAW_ROWS)
                ? staging.pageAfter(organizationId, runId, 0, 100).stream()
                .map(row -> new StagedRowResponse(row.recordNumber(), row.rawValuesJson() == null ? Map.of()
                        : json.readValue(row.rawValuesJson(), new TypeReference<Map<String, String>>() { }),
                        java.util.HexFormat.of().formatHex(row.rawValuesSha256()))).toList() : List.<StagedRowResponse>of();
        UUID previewManifestId = null;
        UUID countManifestId = null;
        UUID approvalId = null;
        if (run.previewDigest() != null) {
            var manifest = processing.preview(organizationId, runId, run.previewDigest()).orElse(null);
            if (manifest != null) {
                previewManifestId = manifest.id();
                if (run.dataset() == ImportDataset.OPENING_STOCK) {
                    var count = processing.openingManifest(organizationId, runId, run.previewDigest()).orElse(null);
                    var approval = processing.cutoverApproval(organizationId, runId, run.previewDigest()).orElse(null);
                    countManifestId = count == null ? null : count.id();
                    approvalId = approval == null ? null : approval.id();
                }
            }
        }
        return new RunView(run.id(), run.sourceId(), run.dataset(), run.storeId(), run.status(), run.version(),
                run.warningCount(), run.blockingCount(), run.createdAt(),
                run.updatedAt(), file.filename(), file.byteSize(), file.retained(), headers,
                run.delimiter() == null ? null : run.delimiter().charAt(0), run.sourceRecordCount(), samples,
                includeRows && run.sourceRecordCount() > samples.size(), includeRows && run.sourceRecordCount() > samples.size()
                        ? samples.getLast().recordNumber() : null, run.failureCode(), run.mappingRevision(),
                run.validationRevision(), run.previewDigest() == null ? null : java.util.HexFormat.of().formatHex(run.previewDigest()),
                run.reconciliationRunId(), run.retryStatus(), run.previewConfirmed(), previewManifestId,
                countManifestId, approvalId, run.duplicateOfRunId(), allowedActions);
    }

    private DataImportSource authorize(UUID actor, UUID organizationId, UUID sourceId, ImportDataset dataset,
            UUID storeId, boolean write) {
        if (sourceId == null || dataset == null || isStoreScoped(dataset) != (storeId != null)) {
            throw new ImportFailure(ImportFailure.Kind.INVALID_INPUT);
        }
        authorizeMembership(actor, organizationId, dataset, storeId, write);
        return sources.find(organizationId, sourceId).orElseThrow(OrganizationUnavailableException::new);
    }

    private OrganizationAccess authorizeMembership(UUID actor, UUID organizationId, ImportDataset dataset,
            UUID storeId, boolean write) {
        if (isStoreScoped(dataset)) {
            return access.requireStore(actor, organizationId, storeId,
                    write ? StoreAction.PREPARE_DATA_IMPORT : StoreAction.READ_STORE, write);
        } else {
            return access.requireOrganizationAction(actor, organizationId, OrganizationAction.MANAGE_DATA_IMPORTS, write);
        }
    }

    private static boolean isStoreScoped(ImportDataset dataset) {
        return dataset == ImportDataset.LOTS || dataset == ImportDataset.OPENING_STOCK
                || dataset == ImportDataset.DAILY_SALES || dataset == ImportDataset.AVAILABILITY;
    }

    private static void validateSourceScope(DataImportSource source, UUID storeId) {
        if (source.storeId() != null && !source.storeId().equals(storeId)) throw new OrganizationUnavailableException();
    }

    private static void validateFilename(String filename) {
        if (filename == null || filename.isBlank() || !filename.equals(filename.strip()) || filename.equals(".") || filename.equals("..")
                || filename.length() > 160 || filename.codePoints().anyMatch(Character::isISOControl)
                || filename.contains("/") || filename.contains("\\")) {
            throw new ImportFailure(ImportFailure.Kind.INVALID_INPUT);
        }
    }

    private static byte[] requestDigest(UUID sourceId, ImportDataset dataset, UUID storeId, String filename,
            char delimiter, byte[] fileHash) {
        var digest = newDigest();
        String request = String.join("\0", "data-import-upload-v1", sourceId.toString(), dataset.name(),
                storeId == null ? "organization" : storeId.toString(), filename, String.valueOf(delimiter));
        digest.update(request.getBytes(StandardCharsets.UTF_8));
        digest.update(fileHash);
        return digest.digest();
    }

    private static byte[] logicalRowHash(List<String> values) {
        var digest = newDigest();
        for (String value : values) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
            digest.update(bytes);
        }
        return digest.digest();
    }

    private static byte[] sha256(byte[] value) {
        return newDigest().digest(value);
    }

    private static MessageDigest newDigest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 is unavailable", impossible); }
    }

    public record UploadResult(RunView run, boolean idempotentReplay) { }
    public record RunPage(List<RunSummary> items, boolean hasMore) {
        public RunPage { items = List.copyOf(items); }
    }
    public record RunView(UUID runId, UUID sourceId, ImportDataset dataset, UUID storeId,
            com.stockrescue.dataimports.domain.ImportRunStatus status, long version, int warningCount, int blockingCount,
            java.time.Instant createdAt,
            java.time.Instant updatedAt, String fileName, int fileSize, boolean fileRetained, List<String> headers,
            Character delimiter, int sourceRecordCount, List<StagedRowResponse> rows, boolean hasMore,
            Integer nextAfterRecordNumber, String failureCode, int mappingRevision, int validationRevision,
            String previewSha256, UUID reconciliationRunId,
            com.stockrescue.dataimports.domain.ImportRunStatus retryStatus, boolean previewConfirmed,
            UUID previewManifestId, UUID countManifestId, UUID approvalId, UUID duplicateOfRunId,
            List<ImportRunActionPolicy.Action> allowedActions) {
        public RunView { headers = List.copyOf(headers); rows = List.copyOf(rows); allowedActions = List.copyOf(allowedActions); }
    }
    public record StagedRowResponse(int recordNumber, Map<String, String> values, String valuesSha256) {
        public StagedRowResponse { values = Map.copyOf(values); }
    }
}
