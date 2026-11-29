package com.stockrescue.dataimports.http;

import java.sql.SQLException;
import java.util.Set;

import com.stockrescue.access.application.OrganizationUnavailableException;
import com.stockrescue.catalog.domain.CatalogFailure;
import com.stockrescue.dataimports.application.CsvImportException;
import com.stockrescue.dataimports.application.ImportFailure;
import com.stockrescue.dataimports.domain.ImportRunConflict;
import com.stockrescue.platform.http.ApiProblem;
import com.stockrescue.platform.http.ApiProblems;
import com.stockrescue.platform.http.ProblemCode;
import com.stockrescue.saleshistory.domain.SalesHistoryFailure;
import com.stockrescue.stores.domain.StoreFailure;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(basePackageClasses = DataImportController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class DataImportErrorHandler {
    private final ApiProblems problems;

    public DataImportErrorHandler(ApiProblems problems) { this.problems = problems; }

    @ExceptionHandler(OrganizationUnavailableException.class)
    public ResponseEntity<ApiProblem> unavailable() {
        return response(HttpStatus.NOT_FOUND, ProblemCode.RESOURCE_NOT_FOUND, "The requested import resource is unavailable.");
    }

    @ExceptionHandler(CsvImportException.class)
    public ResponseEntity<ApiProblem> invalidCsv(CsvImportException failure) {
        if (failure.code() == CsvImportException.Code.PROCESSING_TIMEOUT) {
            return response(HttpStatus.SERVICE_UNAVAILABLE, ProblemCode.SERVICE_UNAVAILABLE,
                    "CSV processing exceeded its time limit. Retry the same request identity.");
        }
        String detail = failure.recordNumber() > 0
                ? "CSV structure is invalid at logical record " + failure.recordNumber() + ", physical line " + failure.physicalLine() + "."
                : "CSV encoding, headers, delimiter, or record structure is invalid.";
        return response(HttpStatus.UNPROCESSABLE_CONTENT, ProblemCode.IMPORT_INVALID_CSV, detail);
    }

    @ExceptionHandler(ImportFailure.class)
    public ResponseEntity<ApiProblem> failure(ImportFailure failure) {
        return switch (failure.kind()) {
            case INVALID_INPUT -> response(HttpStatus.BAD_REQUEST, ProblemCode.INVALID_REQUEST, "Review the import request fields.");
            case CONFLICT -> response(HttpStatus.CONFLICT, ProblemCode.IMPORT_CONFLICT,
                    "The import could not be completed because its state or source data changed. Reload and review the current run before continuing.");
            case INVALID_TRANSITION -> response(HttpStatus.CONFLICT, ProblemCode.IMPORT_INVALID_TRANSITION,
                    "This run no longer allows that action. Reload it and use one of the actions currently shown.");
            case STALE_PREVIEW -> response(HttpStatus.CONFLICT, ProblemCode.IMPORT_STALE_PREVIEW,
                    "The reviewed import changed. Reload it, review the current preview and confirm it again.");
            case SOURCE_IDENTITY_CONFLICT -> response(HttpStatus.CONFLICT, ProblemCode.IMPORT_SOURCE_IDENTITY_CONFLICT,
                    "This source identity is already bound to different business data. Correct the source or mapping, then review a new preview.");
            case RUN_EXPIRED -> response(HttpStatus.CONFLICT, ProblemCode.IMPORT_RUN_EXPIRED,
                    "This import expired after inactivity and cannot be resumed. Create a new import run from the source file.");
            case CUTOVER_ALREADY_ACTIVATED -> response(HttpStatus.CONFLICT, ProblemCode.IMPORT_CUTOVER_ALREADY_ACTIVATED,
                    "This physical opening was already activated. Inspect its saved outcome and current inventory; do not approve or activate it again.");
            case CUTOVER_SAFETY_EVIDENCE_CHANGED -> response(HttpStatus.CONFLICT, ProblemCode.IMPORT_CUTOVER_SAFETY_EVIDENCE_CHANGED,
                    "The physical-count evidence changed after review. Recount the complete store scope, create a new preview and obtain independent approval.");
            case CUTOVER_INDEPENDENT_APPROVER_REQUIRED -> response(HttpStatus.CONFLICT,
                    ProblemCode.IMPORT_CUTOVER_INDEPENDENT_APPROVER_REQUIRED,
                    "A different authorized operator must approve the physical count than the person who counted or confirmed it.");
            case HISTORICAL_DATE_NOT_CLOSED -> response(HttpStatus.UNPROCESSABLE_CONTENT,
                    ProblemCode.IMPORT_HISTORICAL_DATE_NOT_CLOSED,
                    "The business date is no longer a closed store-local date. Create a new import for a fully closed date.");
            case TOO_LARGE -> response(HttpStatus.CONTENT_TOO_LARGE, ProblemCode.REQUEST_TOO_LARGE, "The CSV exceeds the configured upload limit.");
            case RATE_LIMITED -> ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                    .header("Retry-After", "2").body(problems.create(HttpStatus.TOO_MANY_REQUESTS, ProblemCode.IMPORT_RATE_LIMITED,
                            "Import processing is at capacity. Retry shortly."));
            case QUOTA_EXCEEDED -> response(HttpStatus.CONFLICT, ProblemCode.IMPORT_QUOTA_EXCEEDED,
                    "The organization has reached its retained import storage limit.");
            case PROCESSING_TIMEOUT -> response(HttpStatus.SERVICE_UNAVAILABLE, ProblemCode.SERVICE_UNAVAILABLE,
                    "Import processing exceeded its time limit. Check the current run status, then retry that run.");
            case VALIDATION_LIMIT -> response(HttpStatus.UNPROCESSABLE_CONTENT, ProblemCode.IMPORT_INVALID_CSV,
                    "Validation produced more issues than this run can safely report. Correct the source or mapping and validate again.");
            case ACTIVATION_LIMIT -> response(HttpStatus.UNPROCESSABLE_CONTENT, ProblemCode.IMPORT_ACTIVATION_LIMIT,
                    "This dataset exceeds its row limit. Split ordinary imports into separately reviewed files; a physical opening must contain the complete store count in one file and cannot be split into partial openings.");
        };
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiProblem> conflict(DataIntegrityViolationException failure) {
        if (!expectedConstraintConflict(failure)) throw failure;
        return response(HttpStatus.CONFLICT, ProblemCode.IMPORT_CONFLICT,
                "The import conflicts with current organization data. Reload and review the current run before continuing.");
    }

    @ExceptionHandler(ImportRunConflict.class)
    public ResponseEntity<ApiProblem> concurrentRunConflict() {
        return response(HttpStatus.CONFLICT, ProblemCode.IMPORT_CONFLICT,
                "The run changed while this request was being processed. Reload it and review the current state.");
    }

    @ExceptionHandler(CatalogFailure.class)
    public ResponseEntity<ApiProblem> catalogConflict(CatalogFailure failure) {
        if (failure.kind() == CatalogFailure.Kind.GTIN_REVIEW_REQUIRED) {
            return response(HttpStatus.CONFLICT, ProblemCode.GTIN_REVIEW_REQUIRED,
                    "Potential matches for this GTIN changed. Review the current catalog matches before retrying.");
        }
        if (failure.kind() == CatalogFailure.Kind.AMBIGUOUS_LOT_IDENTITY) {
            return response(HttpStatus.CONFLICT, ProblemCode.AMBIGUOUS_LOT_IDENTITY,
                    "More than one manufacturer lot matches this code. Select the confirmed manufacturer identity key and review the mapping again.");
        }
        if (failure.kind() == CatalogFailure.Kind.INACTIVE) {
            return response(HttpStatus.CONFLICT, ProblemCode.CATALOG_INACTIVE,
                    "The catalog record or its parent is inactive. Choose a current record or contact an authorized catalog administrator.");
        }
        if (failure.kind() == CatalogFailure.Kind.CONFLICT) {
            return response(HttpStatus.CONFLICT, ProblemCode.CATALOG_CONFLICT,
                    "Catalog data changed or conflicts with the saved record. Reload the catalog entry and review the request.");
        }
        return response(HttpStatus.UNPROCESSABLE_CONTENT, ProblemCode.INVALID_REQUEST,
                "Review the catalog identity and metadata, then correct the source or mapping.");
    }

    @ExceptionHandler(StoreFailure.class)
    public ResponseEntity<ApiProblem> storeConflict() {
        return response(HttpStatus.CONFLICT, ProblemCode.IMPORT_CONFLICT,
                "The store changed while this import was being prepared. Reload the run and review its store scope.");
    }

    @ExceptionHandler(SalesHistoryFailure.class)
    public ResponseEntity<ApiProblem> staleHistoryImport(SalesHistoryFailure failure) {
        return switch (failure.kind()) {
            case DATE_NOT_CLOSED -> response(HttpStatus.UNPROCESSABLE_CONTENT,
                    ProblemCode.IMPORT_HISTORICAL_DATE_NOT_CLOSED,
                    "The business date is no longer a closed store-local date. Create a new import for a fully closed date.");
            case STALE_REFERENCE -> response(HttpStatus.CONFLICT, ProblemCode.IMPORT_STALE_PREVIEW,
                    "The store, product or timezone changed after review. Reload the current data, then remap and validate the import again.");
            case SOURCE_IDENTITY_CONFLICT -> response(HttpStatus.CONFLICT, ProblemCode.IMPORT_SOURCE_IDENTITY_CONFLICT,
                    "This source identity already records different historical data. Correct the source or review the existing observation.");
            case INVALID_INPUT -> response(HttpStatus.BAD_REQUEST, ProblemCode.INVALID_REQUEST,
                    "Review the historical observation request fields.");
            case CONFLICT -> response(HttpStatus.CONFLICT, ProblemCode.IMPORT_CONFLICT,
                    "The historical observation changed while this request was processed. Reload and review the current observation.");
        };
    }

    private static boolean expectedConstraintConflict(DataIntegrityViolationException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
                String state = sql.getSQLState();
                return state != null && Set.of("23505", "23503", "23P01").contains(state);
            }
        }
        return false;
    }

    private ResponseEntity<ApiProblem> response(HttpStatus status, ProblemCode code, String detail) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problems.create(status, code, detail));
    }
}
