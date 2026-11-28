package com.stockrescue.saleshistory.http;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import com.stockrescue.saleshistory.application.SalesHistoryService;
import com.stockrescue.saleshistory.domain.ObservationKind;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.security.core.Authentication;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@RequestMapping(value = "/api/v1/organizations/{organizationId}/stores/{storeId}/sales-history", produces = MediaType.APPLICATION_JSON_VALUE)
@SecurityRequirement(name = "session")
public class SalesHistoryController {
    private final SalesHistoryService history;

    public SalesHistoryController(SalesHistoryService history) { this.history = history; }

    @GetMapping("/{kind}")
    @Operation(operationId = "querySalesHistory", summary = "Read one bounded store-scoped analytical history page as known at a chosen time")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = SalesHistoryService.ObservationPage.class)))
    public SalesHistoryService.ObservationPage query(Authentication actor, @PathVariable UUID organizationId,
            @PathVariable UUID storeId, @PathVariable ObservationKind kind,
            @RequestParam LocalDate fromDate, @RequestParam LocalDate toDate,
            @RequestParam(required = false) Instant asKnownAt,
            @RequestParam(required = false) LocalDate afterDate, @RequestParam(required = false) UUID afterId,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
        return history.query(actorId(actor), organizationId, kind, storeId, fromDate, toDate,
                asKnownAt, afterDate, afterId, limit);
    }

    @PostMapping(value = "/{kind}/{observationId}/corrections", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "correctSalesHistoryObservation", summary = "Append an explicit audited correction to one historical observation")
    @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = CorrectionResponse.class)))
    public CorrectionResponse correct(Authentication actor, @PathVariable UUID organizationId, @PathVariable UUID storeId,
            @PathVariable ObservationKind kind, @PathVariable UUID observationId,
            @Valid @RequestBody CorrectionRequest request) {
        var result = history.correct(actorId(actor), organizationId, storeId, kind, observationId,
                request.supersedesRevision(), request.requestId(), request.soldQuantity(), request.inStockFlag(),
                request.sourceReference(), request.reason());
        return new CorrectionResponse(result.observation(), result.idempotentReplay());
    }

    private static UUID actorId(Authentication actor) { return UUID.fromString(actor.getName()); }

    public record CorrectionRequest(@NotNull @Min(1) @Max(1_000_000) Integer supersedesRevision,
            @NotNull UUID requestId, @PositiveOrZero Long soldQuantity, Boolean inStockFlag,
            @NotBlank @Size(max = 256) String sourceReference, @NotBlank @Size(max = 500) String reason) { }
    public record CorrectionResponse(com.stockrescue.saleshistory.domain.SalesHistoryObservation observation,
            boolean idempotentReplay) { }
}
