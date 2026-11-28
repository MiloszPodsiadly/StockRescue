package com.stockrescue.dataimports.http;

import com.stockrescue.access.application.OrganizationUnavailableException;
import com.stockrescue.catalog.domain.CatalogFailure;
import com.stockrescue.dataimports.application.CsvImportException;
import com.stockrescue.dataimports.application.ImportFailure;
import com.stockrescue.dataimports.domain.ImportRunConflict;
import com.stockrescue.platform.http.ApiProblem;
import com.stockrescue.platform.http.ApiProblems;
import com.stockrescue.platform.http.ProblemCode;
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
            case CONFLICT -> response(HttpStatus.CONFLICT, ProblemCode.IMPORT_CONFLICT, "The import identity already exists with different reviewed content.");
            case TOO_LARGE -> response(HttpStatus.CONTENT_TOO_LARGE, ProblemCode.REQUEST_TOO_LARGE, "The CSV exceeds the configured upload limit.");
            case RATE_LIMITED -> ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                    .header("Retry-After", "2").body(problems.create(HttpStatus.TOO_MANY_REQUESTS, ProblemCode.IMPORT_RATE_LIMITED,
                            "Import processing is at capacity. Retry shortly."));
            case QUOTA_EXCEEDED -> response(HttpStatus.CONFLICT, ProblemCode.IMPORT_QUOTA_EXCEEDED,
                    "The organization has reached its retained import storage limit.");
            case PROCESSING_TIMEOUT -> response(HttpStatus.SERVICE_UNAVAILABLE, ProblemCode.SERVICE_UNAVAILABLE,
                    "CSV processing exceeded its time limit. Retry the same request identity.");
            case VALIDATION_LIMIT -> response(HttpStatus.UNPROCESSABLE_CONTENT, ProblemCode.IMPORT_INVALID_CSV,
                    "Validation exceeded the bounded issue limit. Correct or split the source file and retry.");
            case ACTIVATION_LIMIT -> response(HttpStatus.UNPROCESSABLE_CONTENT, ProblemCode.IMPORT_INVALID_CSV,
                    "This reviewed run exceeds the bounded atomic activation size. Split it into smaller reviewed runs.");
        };
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiProblem> conflict() {
        return response(HttpStatus.CONFLICT, ProblemCode.IMPORT_CONFLICT,
                "The import conflicts with current organization data or limits. Review the run and retry.");
    }

    @ExceptionHandler(ImportRunConflict.class)
    public ResponseEntity<ApiProblem> concurrentRunConflict() { return conflict(); }

    @ExceptionHandler(CatalogFailure.class)
    public ResponseEntity<ApiProblem> catalogConflict(CatalogFailure failure) {
        if (failure.kind() == CatalogFailure.Kind.GTIN_REVIEW_REQUIRED) {
            return response(HttpStatus.CONFLICT, ProblemCode.GTIN_REVIEW_REQUIRED,
                    "Potential matches for this GTIN changed. Review the current catalog matches before retrying.");
        }
        return conflict();
    }

    @ExceptionHandler(StoreFailure.class)
    public ResponseEntity<ApiProblem> storeConflict() { return conflict(); }

    private ResponseEntity<ApiProblem> response(HttpStatus status, ProblemCode code, String detail) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problems.create(status, code, detail));
    }
}
