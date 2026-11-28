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
        return failure.kind() == SalesHistoryFailure.Kind.INVALID_INPUT
                ? response(HttpStatus.BAD_REQUEST, ProblemCode.INVALID_REQUEST, "Review the historical observation request fields.")
                : response(HttpStatus.CONFLICT, ProblemCode.IMPORT_CONFLICT, "The historical observation changed or conflicts with an existing source.");
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiProblem> integrityConflict() {
        return response(HttpStatus.CONFLICT, ProblemCode.IMPORT_CONFLICT, "The historical observation conflicts with current organization data.");
    }

    private ResponseEntity<ApiProblem> response(HttpStatus status, ProblemCode code, String detail) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problems.create(status, code, detail));
    }
}
