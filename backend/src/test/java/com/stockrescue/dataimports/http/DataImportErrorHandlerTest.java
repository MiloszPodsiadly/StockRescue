package com.stockrescue.dataimports.http;

import com.stockrescue.dataimports.domain.ImportRunConflict;
import com.stockrescue.platform.http.ApiProblems;
import com.stockrescue.platform.http.ProblemCode;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

class DataImportErrorHandlerTest {
    @Test
    void concurrentRunUpdateUsesTheImportConflictResponse() {
        var handler = new DataImportErrorHandler(new ApiProblems(new ObjectMapper()));

        var response = handler.concurrentRunConflict();

        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(response.getBody().code()).isEqualTo(ProblemCode.IMPORT_CONFLICT);
    }
}
