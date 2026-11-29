package com.stockrescue.dataimports.http;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import com.stockrescue.dataimports.application.CsvImportException;
import com.stockrescue.dataimports.application.ImportFailure;
import com.stockrescue.dataimports.application.ImportActivationService;
import com.stockrescue.dataimports.application.ImportSourceService;
import com.stockrescue.dataimports.application.ImportUploadAdmission;
import com.stockrescue.dataimports.application.ImportUploadService;
import com.stockrescue.dataimports.application.ImportProcessingService;
import com.stockrescue.dataimports.application.ImportCutoverService;
import com.stockrescue.dataimports.application.DataImportEventDeliveryService;
import com.stockrescue.dataimports.domain.DataImportSource;
import com.stockrescue.dataimports.domain.ImportDataset;
import com.stockrescue.dataimports.domain.ImportRunStatus;
import com.stockrescue.platform.http.ApiProblem;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import jakarta.validation.constraints.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@RequestMapping(value = "/api/v1/organizations/{organizationId}/data-imports", produces = MediaType.APPLICATION_JSON_VALUE)
@SecurityRequirement(name = "session")
@ApiResponses({
        @ApiResponse(responseCode = "400", description = "Invalid import parameters", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ApiProblem.class))),
        @ApiResponse(responseCode = "401", description = "Authentication required", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ApiProblem.class))),
        @ApiResponse(responseCode = "403", description = "CSRF or action denied", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ApiProblem.class))),
        @ApiResponse(responseCode = "404", description = "Organization, source, store or run unavailable", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ApiProblem.class))),
        @ApiResponse(responseCode = "409", description = "Changed replay or storage quota conflict", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ApiProblem.class))),
        @ApiResponse(responseCode = "413", description = "Upload exceeds the byte or organization storage limit", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ApiProblem.class))),
        @ApiResponse(responseCode = "422", description = "CSV structure is invalid", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ApiProblem.class))),
        @ApiResponse(responseCode = "429", description = "Upload processing capacity is full", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ApiProblem.class)))
})
public class DataImportController {
    @Schema(name="DataImportEventRedriveRequest")
    public record EventRedriveRequest(@NotNull UUID requestId,@NotNull @Min(0) Long expectedClaimVersion,
            @NotNull @Min(0) Integer expectedAttemptCount,@NotBlank @Pattern(regexp="[0-9a-f]{64}") String sourceFingerprint,
            @NotBlank @Size(max=500) String reason,@NotBlank @Size(max=256) String evidenceReference) {
        DataImportEventDeliveryService.RedriveRequest command() {
            return new DataImportEventDeliveryService.RedriveRequest(requestId,expectedClaimVersion,
                    expectedAttemptCount,sourceFingerprint,reason,evidenceReference);
        }
    }

    private final ImportSourceService sources;
    private final ImportUploadService uploads;
    private final ImportUploadAdmission admission;
    private final ImportProcessingService processing;
    private final ImportActivationService activation;
    private final ImportCutoverService cutover;
    private final DataImportEventDeliveryService eventDelivery;

    public DataImportController(ImportSourceService sources, ImportUploadService uploads,
            ImportUploadAdmission admission, ImportProcessingService processing, ImportActivationService activation,
            ImportCutoverService cutover,DataImportEventDeliveryService eventDelivery) {
        this.sources = sources;
        this.uploads = uploads;
        this.admission = admission;
        this.processing = processing;
        this.activation = activation;
        this.cutover = cutover;
        this.eventDelivery=eventDelivery;
    }

    @PostMapping(value = "/sources", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "registerDataImportSource", summary = "Organization administrator registers an immutable organization or store-scoped source identity")
    @ApiResponse(responseCode = "201", content = @Content(schema = @Schema(implementation = DataImportSource.class)))
    public ResponseEntity<DataImportSource> registerSource(Authentication actor, @PathVariable UUID organizationId,
            @Valid @RequestBody RegisterSourceRequest request) {
        var source = sources.register(actor(actor), organizationId, request.sourceKey(), request.kind(), request.displayName(), request.storeId());
        return ResponseEntity.status(HttpStatus.CREATED).body(source);
    }

    @GetMapping("/sources")
    @Operation(operationId = "listDataImportSources", summary = "List the current member's organization and assigned-store import sources")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ImportSourceService.SourcePage.class)))
    public ImportSourceService.SourcePage listSources(Authentication actor, @PathVariable UUID organizationId,
            @RequestParam(defaultValue = "0") @Min(0) @Max(10000) int offset,
            @RequestParam(defaultValue = "25") @Min(1) @Max(100) int limit) {
        return sources.list(actor(actor), organizationId, offset, limit);
    }

    @GetMapping("/templates/{dataset}")
    @Operation(operationId = "getDataImportTemplate", summary = "Return the versioned canonical fields for a supported import dataset")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ImportProcessingService.TemplateView.class)))
    public ImportProcessingService.TemplateView template(Authentication actor, @PathVariable UUID organizationId,
            @PathVariable ImportDataset dataset) {
        return processing.template(actor(actor), organizationId, dataset, uploads.maximumUploadBytes());
    }

    @GetMapping("/runs")
    @Operation(operationId = "listDataImportRuns", summary = "List bounded current import runs visible to the organization member and their assigned stores")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ImportUploadService.RunPage.class)))
    public ImportUploadService.RunPage listRuns(Authentication actor, @PathVariable UUID organizationId,
            @RequestParam(defaultValue = "0") @Min(0) @Max(10000) int offset,
            @RequestParam(defaultValue = "25") @Min(1) @Max(100) int limit,
            @RequestParam(required = false) ImportDataset dataset,
            @RequestParam(required = false) ImportRunStatus status,
            @RequestParam(required = false) UUID sourceId,
            @RequestParam(required = false) UUID storeId) {
        return uploads.list(actor(actor), organizationId, dataset, status, sourceId, storeId, offset, limit);
    }

    @PostMapping(value = "/uploads", consumes = "text/csv")
    @Operation(operationId = "uploadImportCsv", summary = "Upload a bounded UTF-8 CSV and atomically persist its private file and parsed staging rows",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    content = @Content(mediaType = "text/csv", schema = @Schema(type = "string", format = "binary"))))
    @ApiResponses({
            @ApiResponse(responseCode = "201", description = "File and all parsed rows committed atomically", content = @Content(schema = @Schema(implementation = UploadResponse.class))),
            @ApiResponse(responseCode = "200", description = "Unchanged idempotent upload replay", content = @Content(schema = @Schema(implementation = UploadResponse.class)))
    })
    public ResponseEntity<UploadResponse> upload(Authentication actor, @PathVariable UUID organizationId,
            @RequestHeader("Idempotency-Key") UUID requestId, @RequestParam UUID sourceId,
            @RequestParam ImportDataset dataset, @RequestParam(required = false) UUID storeId,
            @RequestParam @NotBlank @Size(max = 160) String filename, @RequestParam Delimiter delimiter,
            @Parameter(hidden = true) HttpServletRequest request) throws IOException {
        if (!admission.tryAcquire()) throw new ImportFailure(ImportFailure.Kind.RATE_LIMITED);
        try {
            var user = actor(actor);
            uploads.authorizeUpload(user, organizationId, sourceId, dataset, storeId);
            validateContentType(request.getContentType());
            if (request.getContentLengthLong() > uploads.maximumUploadBytes()) {
                throw new ImportFailure(ImportFailure.Kind.TOO_LARGE);
            }
            byte[] content = readBounded(request, uploads.maximumUploadBytes());
            var result = uploads.upload(user, organizationId, sourceId, dataset, storeId, requestId, filename,
                    delimiter.character, content);
            return ResponseEntity.status(result.idempotentReplay() ? HttpStatus.OK : HttpStatus.CREATED)
                    .body(new UploadResponse(result.run(), result.idempotentReplay()));
        } finally {
            admission.release();
        }
    }

    @GetMapping("/runs/{runId}")
    @Operation(operationId = "getDataImportRun", summary = "Inspect a durable import run and a bounded keyset page of parsed values")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ImportUploadService.RunView.class)))
    public ImportUploadService.RunView run(Authentication actor, @PathVariable UUID organizationId, @PathVariable UUID runId,
            @RequestParam(defaultValue = "0") @Min(0) @Max(100000) int afterRecordNumber,
            @RequestParam(defaultValue = "25") @Min(1) @Max(100) int limit) {
        return uploads.inspect(actor(actor), organizationId, runId, afterRecordNumber, limit);
    }

    @GetMapping("/runs/{runId}/event-delivery")
    @Operation(operationId="getDataImportEventDelivery",summary="Read event delivery separately from business activation status")
    @ApiResponse(responseCode="200",content=@Content(schema=@Schema(implementation=DataImportEventDeliveryService.DeliveryView.class)))
    public DataImportEventDeliveryService.DeliveryView eventDelivery(Authentication actor,
            @PathVariable UUID organizationId,@PathVariable UUID runId) {
        return eventDelivery.inspect(actor(actor),organizationId,runId);
    }

    @PostMapping(value="/runs/{runId}/event-delivery/redrives",consumes=MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId="requestDataImportEventRedrive",summary="Request an audited retry of the same immutable activation event")
    @ApiResponse(responseCode="200",content=@Content(schema=@Schema(implementation=DataImportEventDeliveryService.RedriveResult.class)))
    public DataImportEventDeliveryService.RedriveResult redriveEvent(Authentication actor,
            @PathVariable UUID organizationId,@PathVariable UUID runId,@Valid @RequestBody EventRedriveRequest request) {
        return eventDelivery.redrive(actor(actor),organizationId,runId,request.command());
    }

    @PostMapping(value = "/runs/{runId}/mapping", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "saveDataImportMapping", summary = "Save an immutable, explicitly versioned mapping for a scanned import")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ImportProcessingService.MappingView.class)))
    public ImportProcessingService.MappingView mapping(Authentication actor, @PathVariable UUID organizationId,
            @PathVariable UUID runId, @Valid @RequestBody ImportProcessingService.MappingRequest request) {
        return processing.saveMapping(actor(actor), organizationId, runId, request);
    }

    @GetMapping("/runs/{runId}/mapping")
    @Operation(operationId = "getDataImportMapping", summary = "Read the exact persisted mapping revision for a resumable import run")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ImportProcessingService.MappingView.class)))
    public ImportProcessingService.MappingView mapping(Authentication actor, @PathVariable UUID organizationId,
            @PathVariable UUID runId) {
        return processing.getMapping(actor(actor), organizationId, runId);
    }

    @PostMapping("/runs/{runId}/abort")
    @Operation(operationId = "abortDataImportRun", summary = "Safely abort an import before activation and return the durable outcome")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ImportProcessingService.AbortView.class)))
    public ImportProcessingService.AbortView abort(Authentication actor, @PathVariable UUID organizationId,
            @PathVariable UUID runId) {
        return processing.abort(actor(actor), organizationId, runId);
    }

    @PostMapping("/runs/{runId}/validation")
    @Operation(operationId = "validateDataImportRun", summary = "Validate the active mapping without writing canonical business data")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ImportProcessingService.ValidationResult.class)))
    public ImportProcessingService.ValidationResult validate(Authentication actor, @PathVariable UUID organizationId,
            @PathVariable UUID runId) {
        return processing.validate(actor(actor), organizationId, runId);
    }

    @GetMapping("/runs/{runId}/issues")
    @Operation(operationId = "listDataImportIssues", summary = "Read one bounded page of issues from one immutable validation revision")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ImportProcessingService.IssuePage.class)))
    public ImportProcessingService.IssuePage issues(Authentication actor, @PathVariable UUID organizationId,
            @PathVariable UUID runId, @RequestParam int validationRevision,
            @RequestParam(required = false) UUID afterIssueId,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit,
            @RequestParam(required = false) @Pattern(regexp = "[A-Z][A-Z0-9_]{0,79}") String code,
            @RequestParam(required = false) @Pattern(regexp = "WARNING|ERROR") String severity,
            @RequestParam(required = false) @Min(1) @Max(100000) Integer recordNumber,
            @RequestParam(required = false) @Pattern(regexp = "[a-z][a-z0-9_]{0,79}") String fieldKey) {
        return processing.issues(actor(actor), organizationId, runId, validationRevision, afterIssueId, limit,
                code, severity, recordNumber, fieldKey);
    }

    @GetMapping(value = "/runs/{runId}/issues.csv", produces = "text/csv")
    @Operation(operationId = "exportDataImportIssueReport", summary = "Download a bounded, formula-neutralized CSV page of safe validation issues")
    @ApiResponse(responseCode = "200", content = @Content(mediaType = "text/csv", schema = @Schema(type = "string", format = "binary")))
    public ResponseEntity<byte[]> issueReport(Authentication actor, @PathVariable UUID organizationId,
            @PathVariable UUID runId, @RequestParam int validationRevision,
            @RequestParam(required = false) UUID afterIssueId,
            @RequestParam(defaultValue = "250") @Min(1) @Max(500) int limit,
            @RequestParam(required = false) @Pattern(regexp = "[A-Z][A-Z0-9_]{0,79}") String code,
            @RequestParam(required = false) @Pattern(regexp = "WARNING|ERROR") String severity,
            @RequestParam(required = false) @Min(1) @Max(100000) Integer recordNumber,
            @RequestParam(required = false) @Pattern(regexp = "[a-z][a-z0-9_]{0,79}") String fieldKey) {
        var report = processing.issueReport(actor(actor), organizationId, runId, validationRevision, afterIssueId, limit,
                code, severity, recordNumber, fieldKey);
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("text/csv; charset=UTF-8"));
        headers.setContentDisposition(ContentDisposition.attachment().filename("data-import-issues.csv").build());
        headers.set("X-Has-More", Boolean.toString(report.hasMore()));
        if (report.nextAfterIssueId() != null) headers.set("X-Next-Issue-Id", report.nextAfterIssueId().toString());
        return ResponseEntity.ok().headers(headers).body(report.content());
    }

    @PostMapping("/runs/{runId}/preview")
    @Operation(operationId = "createDataImportPreview", summary = "Materialize an immutable dry-run manifest bound to the current validation and canonical reference revisions")
    @ApiResponse(responseCode = "201", content = @Content(schema = @Schema(implementation = ImportProcessingService.PreviewView.class)))
    public ResponseEntity<ImportProcessingService.PreviewView> preview(Authentication actor,
            @PathVariable UUID organizationId, @PathVariable UUID runId,
            @Valid @RequestBody(required = false) ImportProcessingService.PreviewRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(processing.createPreview(actor(actor), organizationId, runId, request));
    }

    @GetMapping("/runs/{runId}/preview")
    @Operation(operationId = "getDataImportPreview", summary = "Read one bounded preview page at an exact mapping and validation revision")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ImportProcessingService.PreviewPage.class)))
    public ImportProcessingService.PreviewPage preview(Authentication actor, @PathVariable UUID organizationId,
            @PathVariable UUID runId, @RequestParam int mappingRevision, @RequestParam int validationRevision,
            @RequestParam(defaultValue = "0") @Min(0) @Max(100000) int afterRecordNumber,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
        return processing.preview(actor(actor), organizationId, runId, mappingRevision, validationRevision,
                afterRecordNumber, limit);
    }

    @PostMapping(value = "/runs/{runId}/preview/confirm", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "confirmDataImportPreview", summary = "Acknowledge warnings and confirm the exact current preview fingerprint")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ImportProcessingService.ConfirmationView.class)))
    public ImportProcessingService.ConfirmationView confirmPreview(Authentication actor,
            @PathVariable UUID organizationId, @PathVariable UUID runId,
            @Valid @RequestBody ImportProcessingService.ConfirmationRequest request) {
        return processing.confirmPreview(actor(actor), organizationId, runId, request);
    }

    @PostMapping(value = "/runs/{runId}/cutover-approval", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "approveOpeningCutover", summary = "Independently approve the exact current physical count for an import-onboarding store")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Exact approval replay or cutover is ready for activation", content = @Content(schema = @Schema(implementation = ImportCutoverService.CutoverApprovalView.class))),
            @ApiResponse(responseCode = "409", description = "The preview or physical evidence changed, or approval is not independent", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ApiProblem.class)))
    })
    public ImportCutoverService.CutoverApprovalView approveCutover(Authentication actor,
            @PathVariable UUID organizationId, @PathVariable UUID runId,
            @Valid @RequestBody ImportCutoverService.CutoverApprovalRequest request) {
        return cutover.approve(actor(actor), organizationId, runId, request);
    }

    @PostMapping(value = "/runs/{runId}/activate", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "activateDataImportRun", summary = "Atomically activate one exact, confirmed store, catalog, lot or historical observation preview")
    @ApiResponses({
            @ApiResponse(responseCode = "201", description = "Reviewed import activated", content = @Content(schema = @Schema(implementation = ImportActivationService.ActivationResult.class))),
            @ApiResponse(responseCode = "200", description = "Exact activation replay or equivalent prior activation returned without duplicate effects", content = @Content(schema = @Schema(implementation = ImportActivationService.ActivationResult.class))),
            @ApiResponse(responseCode = "409", description = "Preview, permission, identity or canonical state changed", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ApiProblem.class))),
            @ApiResponse(responseCode = "422", description = "Reviewed run exceeds the atomic activation bound", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ApiProblem.class)))
    })
    public ResponseEntity<ImportActivationService.ActivationResult> activate(Authentication actor,
            @PathVariable UUID organizationId, @PathVariable UUID runId,
            @Valid @RequestBody ImportActivationService.ActivateImportRequest request) {
        var result = activation.activate(actor(actor), organizationId, runId, request);
        return ResponseEntity.status(result.idempotentReplay() || result.status() == com.stockrescue.dataimports.domain.ImportRunStatus.DUPLICATE
                ? HttpStatus.OK : HttpStatus.CREATED).body(result);
    }

    @GetMapping("/runs/{runId}/activation-outcome")
    @Operation(operationId = "getDataImportActivationOutcome", summary = "Read the durable outcome of an already committed import with current read authorization")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = ImportActivationService.ActivationResult.class)))
    public ImportActivationService.ActivationResult activationOutcome(Authentication actor,
            @PathVariable UUID organizationId, @PathVariable UUID runId) {
        return activation.recoverOutcome(actor(actor), organizationId, runId);
    }

    private static byte[] readBounded(HttpServletRequest request, int maximum) throws IOException {
        try (var input = request.getInputStream(); var output = new ByteArrayOutputStream(Math.min(maximum, 64 * 1024))) {
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = input.read(buffer)) != -1) {
                if (total > maximum - read) throw new ImportFailure(ImportFailure.Kind.TOO_LARGE);
                output.write(buffer, 0, read);
                total += read;
            }
            return output.toByteArray();
        }
    }

    private static void validateContentType(String rawContentType) {
        try {
            var contentType = MediaType.parseMediaType(rawContentType);
            var charset = contentType.getCharset();
            if (!MediaType.parseMediaType("text/csv").isCompatibleWith(contentType)
                    || charset != null && !StandardCharsets.UTF_8.equals(charset)) {
                throw new CsvImportException(CsvImportException.Code.INVALID_ENCODING, 0, 0);
            }
        } catch (IllegalArgumentException invalidContentType) {
            throw new CsvImportException(CsvImportException.Code.INVALID_ENCODING, 0, 0);
        }
    }

    private static UUID actor(Authentication actor) { return UUID.fromString(actor.getName()); }

    public enum Delimiter {
        COMMA(','), SEMICOLON(';');
        private final char character;
        Delimiter(char character) { this.character = character; }
    }

    public record RegisterSourceRequest(@NotBlank @Size(max = 128) String sourceKey,
            @NotNull DataImportSource.Kind kind, @NotBlank @Size(max = 160) String displayName, UUID storeId) { }

    public record UploadResponse(ImportUploadService.RunView run, boolean idempotentReplay) { }
}
