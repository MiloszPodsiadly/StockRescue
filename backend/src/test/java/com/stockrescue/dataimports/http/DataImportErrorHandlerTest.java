package com.stockrescue.dataimports.http;

import java.sql.SQLException;

import com.stockrescue.catalog.domain.CatalogFailure;
import com.stockrescue.dataimports.application.CsvImportException;
import com.stockrescue.dataimports.application.ImportFailure;
import com.stockrescue.dataimports.domain.ImportRunConflict;
import com.stockrescue.platform.http.ApiProblem;
import com.stockrescue.platform.http.ApiProblems;
import com.stockrescue.platform.http.ProblemCode;
import com.stockrescue.saleshistory.domain.SalesHistoryFailure;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

class DataImportErrorHandlerTest {
    private final DataImportErrorHandler handler = new DataImportErrorHandler(new ApiProblems(new ObjectMapper()));

    @Test
    void concurrentRunUpdateUsesTheImportConflictResponse() {
        var response = handler.concurrentRunConflict();

        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(response.getBody().code()).isEqualTo(ProblemCode.IMPORT_CONFLICT);
    }

    @Test
    void staleAndPermanentImportFailuresHaveActionableStableProblems() {
        assertProblem(handler.failure(new ImportFailure(ImportFailure.Kind.STALE_PREVIEW)), 409,
                ProblemCode.IMPORT_STALE_PREVIEW,
                "The reviewed import changed. Reload it, review the current preview and confirm it again.");
        assertProblem(handler.failure(new ImportFailure(ImportFailure.Kind.INVALID_TRANSITION)), 409,
                ProblemCode.IMPORT_INVALID_TRANSITION,
                "This run no longer allows that action. Reload it and use one of the actions currently shown.");
        assertProblem(handler.failure(new ImportFailure(ImportFailure.Kind.RUN_EXPIRED)), 409,
                ProblemCode.IMPORT_RUN_EXPIRED,
                "This import expired after inactivity and cannot be resumed. Create a new import run from the source file.");
        assertProblem(handler.failure(new ImportFailure(ImportFailure.Kind.HISTORICAL_DATE_NOT_CLOSED)), 422,
                ProblemCode.IMPORT_HISTORICAL_DATE_NOT_CLOSED,
                "The business date is no longer a closed store-local date. Create a new import for a fully closed date.");
        assertProblem(handler.failure(new ImportFailure(ImportFailure.Kind.CUTOVER_ALREADY_ACTIVATED)), 409,
                ProblemCode.IMPORT_CUTOVER_ALREADY_ACTIVATED,
                "This physical opening was already activated. Inspect its saved outcome and current inventory; do not approve or activate it again.");
        assertProblem(handler.failure(new ImportFailure(ImportFailure.Kind.CUTOVER_SAFETY_EVIDENCE_CHANGED)), 409,
                ProblemCode.IMPORT_CUTOVER_SAFETY_EVIDENCE_CHANGED,
                "The physical-count evidence changed after review. Recount the complete store scope, create a new preview and obtain independent approval.");
    }

    @Test
    void capacityAmbiguityAndCatalogIdentityProblemsNameTheCorrectRemediation() {
        var capacity = handler.failure(new ImportFailure(ImportFailure.Kind.ACTIVATION_LIMIT));
        assertProblem(capacity, 422, ProblemCode.IMPORT_ACTIVATION_LIMIT,
                "This dataset exceeds its row limit. Split ordinary imports into separately reviewed files; a physical opening must contain the complete store count in one file and cannot be split into partial openings.");
        assertProblem(handler.catalogConflict(new CatalogFailure(CatalogFailure.Kind.AMBIGUOUS_LOT_IDENTITY)), 409,
                ProblemCode.AMBIGUOUS_LOT_IDENTITY,
                "More than one manufacturer lot matches this code. Select the confirmed manufacturer identity key and review the mapping again.");
        assertProblem(handler.catalogConflict(new CatalogFailure(CatalogFailure.Kind.GTIN_REVIEW_REQUIRED)), 409,
                ProblemCode.GTIN_REVIEW_REQUIRED,
                "Potential matches for this GTIN changed. Review the current catalog matches before retrying.");
    }

    @Test
    void genericConflictsDoNotClaimAnIdentityCollisionOrLeakDatabaseDetails() {
        var response = handler.failure(new ImportFailure(ImportFailure.Kind.CONFLICT));

        assertProblem(response, 409, ProblemCode.IMPORT_CONFLICT,
                "The import could not be completed because its state or source data changed. Reload and review the current run before continuing.");
        assertThat(response.getBody().detail()).doesNotContain("identity collision", "SQL", "23505");
    }

    @Test
    void onlyKnownConstraintViolationsBecomeSafeConflicts() {
        var known = new DataIntegrityViolationException("database details", new SQLException("database details", "23505"));
        assertProblem(handler.conflict(known), 409, ProblemCode.IMPORT_CONFLICT,
                "The import conflicts with current organization data. Reload and review the current run before continuing.");

        var unknown = new DataIntegrityViolationException("database details", new SQLException("database details", "XX000"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> handler.conflict(unknown)).isSameAs(unknown);
    }

    @Test
    void futureHistoricalDateUsesTheSameSafeTaxonomyAcrossImportModules() {
        assertProblem(handler.staleHistoryImport(new SalesHistoryFailure(SalesHistoryFailure.Kind.DATE_NOT_CLOSED)), 422,
                ProblemCode.IMPORT_HISTORICAL_DATE_NOT_CLOSED,
                "The business date is no longer a closed store-local date. Create a new import for a fully closed date.");
    }

    @Test
    void transientProcessingTimeoutUsesRetryableStatusAndCurrentRunGuidance() {
        assertProblem(handler.failure(new ImportFailure(ImportFailure.Kind.PROCESSING_TIMEOUT)), 503,
                ProblemCode.SERVICE_UNAVAILABLE,
                "Import processing exceeded its time limit. Check the current run status, then retry that run.");
        assertProblem(handler.invalidCsv(new CsvImportException(CsvImportException.Code.PROCESSING_TIMEOUT, 0, 0)), 503,
                ProblemCode.SERVICE_UNAVAILABLE,
                "CSV processing exceeded its time limit. Retry the same request identity.");
    }

    private static void assertProblem(ResponseEntity<ApiProblem> response, int status, ProblemCode code, String detail) {
        assertThat(response.getStatusCode().value()).isEqualTo(status);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().status()).isEqualTo(status);
        assertThat(response.getBody().code()).isEqualTo(code);
        assertThat(response.getBody().detail()).isEqualTo(detail);
    }
}
