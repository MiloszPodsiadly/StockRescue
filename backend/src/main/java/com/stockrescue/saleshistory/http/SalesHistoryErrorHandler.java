package com.stockrescue.saleshistory.http;

import com.stockrescue.access.application.OrganizationUnavailableException;
import com.stockrescue.platform.http.ApiProblem;
import com.stockrescue.platform.http.ApiProblems;
import com.stockrescue.platform.http.ProblemCode;
import com.stockrescue.saleshistory.domain.SalesHistoryFailure;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(basePackageClasses = SalesHistoryController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class SalesHistoryErrorHandler {
    private final ApiProblems problems;

    public SalesHistoryErrorHandler(ApiProblems problems) { this.problems = problems; }

    @ExceptionHandler(OrganizationUnavailableException.class)
    public ResponseEntity<ApiProblem> unavailable() {
        return response(HttpStatus.NOT_FOUND, ProblemCode.RESOURCE_NOT_FOUND, "The requested historical observation is unavailable.");
    }

    @ExceptionHandler(SalesHistoryFailure.class)
    public ResponseEntity<ApiProblem> failure(SalesHistoryFailure failure) {
        return switch (failure.kind()) {
            case INVALID_INPUT -> response(HttpStatus.BAD_REQUEST, ProblemCode.INVALID_REQUEST,
                    "Review the historical observation request fields.");
            case DATE_NOT_CLOSED -> response(HttpStatus.UNPROCESSABLE_CONTENT, ProblemCode.IMPORT_HISTORICAL_DATE_NOT_CLOSED,
                    "The business date is no longer a closed store-local date. Create a new import for a fully closed date.");
            case STALE_REFERENCE -> response(HttpStatus.CONFLICT, ProblemCode.IMPORT_STALE_PREVIEW,
                    "The store, product or timezone changed after review. Reload the current data and review the observation again.");
            case SOURCE_IDENTITY_CONFLICT -> response(HttpStatus.CONFLICT, ProblemCode.IMPORT_SOURCE_IDENTITY_CONFLICT,
                    "This source identity already records different historical data. Correct the source or review the existing observation.");
            case CONFLICT -> response(HttpStatus.CONFLICT, ProblemCode.IMPORT_CONFLICT,
                    "The historical observation changed while this request was processed. Reload and review the current observation.");
        };
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiProblem> integrityConflict() {
        return response(HttpStatus.CONFLICT, ProblemCode.IMPORT_CONFLICT, "The historical observation conflicts with current organization data.");
    }

    private ResponseEntity<ApiProblem> response(HttpStatus status, ProblemCode code, String detail) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problems.create(status, code, detail));
    }
}
