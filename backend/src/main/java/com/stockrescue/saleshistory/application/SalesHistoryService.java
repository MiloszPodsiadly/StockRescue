package com.stockrescue.saleshistory.application;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import com.stockrescue.access.application.AccessPolicy;
import com.stockrescue.access.application.EffectivePermissions.StoreAction;
import com.stockrescue.access.application.OrganizationUnavailableException;
import com.stockrescue.platform.audit.AuditWriter;
import com.stockrescue.saleshistory.domain.ObservationKind;
import com.stockrescue.saleshistory.domain.HistoricalBusinessDatePolicy;
import com.stockrescue.saleshistory.domain.SalesHistoryFailure;
import com.stockrescue.saleshistory.domain.SalesHistoryObservation;
import com.stockrescue.saleshistory.domain.SalesHistoryObservation.Quality;
import com.stockrescue.saleshistory.persistence.SalesHistoryRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Scoped analytical history. This service has no dependency on inventory write APIs. */
@Service
public class SalesHistoryService {
    private static final int MAX_PAGE_SIZE = 100;
    private static final long MAX_DATE_RANGE_DAYS = 365;

    private final AccessPolicy access;
    private final SalesHistoryRepository history;
    private final AuditWriter audit;
    private final Clock clock;

    public SalesHistoryService(AccessPolicy access, SalesHistoryRepository history, AuditWriter audit, Clock clock) {
        this.access = access;
        this.history = history;
        this.audit = audit;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public ObservationPage query(UUID actor, UUID organization, ObservationKind kind, UUID store,
            LocalDate from, LocalDate to, Instant asKnownAt, LocalDate afterDate, UUID afterId, int limit) {
        access.requireStore(actor, organization, store, StoreAction.READ_STORE, false);
        if (kind == null) invalid();
        validateRange(from, to, asKnownAt, afterDate, afterId, limit, clock.instant());
        Instant knowledgeTime = asKnownAt == null ? clock.instant() : asKnownAt;
        var page = history.page(organization, kind, store, from, to, knowledgeTime, afterDate, afterId, limit);
        List<SalesHistoryObservation> items = page.items().stream().limit(limit).toList();
        var last = items.isEmpty() ? null : items.getLast();
        return new ObservationPage(kind, store, from, to, knowledgeTime, items, page.hasMore(),
                page.hasMore() && last != null ? last.businessDate() : null,
                page.hasMore() && last != null ? last.id() : null);
    }

    @Transactional(timeout = 30, isolation = Isolation.READ_COMMITTED)
    public ImportedResult activateImported(UUID organization, UUID runId, int recordNumber, int mappingRevision,
            UUID fileId, UUID sourceId, UUID sourceIdentityId, int provenanceRevision, ObservationKind kind, UUID store, UUID product,
            LocalDate businessDate, String timezone,
            long storeVersion, long productVersion, Long soldQuantity, Boolean inStockFlag, String sourceReference) {
        history.lockBusinessIdentity(organization, kind, store, product, businessDate);
        var references = history.lockActiveReferences(organization, store, product);
        if (references == null || !references.storeActive() || !references.productActive()
                || references.storeVersion() != storeVersion || references.productVersion() != productVersion
                || !references.timezone().equals(timezone)) staleReference();
        if (!HistoricalBusinessDatePolicy.isClosed(businessDate, references.timezone(), clock.instant())) {
            throw new SalesHistoryFailure(SalesHistoryFailure.Kind.DATE_NOT_CLOSED);
        }
        var existing = history.byBusinessIdentity(organization, kind, store, product, businessDate, false);
        if (existing.isPresent()) {
            var current = existing.orElseThrow();
            if (!current.sourceId().equals(sourceId) || !current.sourceIdentityId().equals(sourceIdentityId)
                    || !current.storeTimezone().equals(timezone)
                    || !sameMeasure(kind, current, soldQuantity, inStockFlag)
                    || !current.sourceReference().equals(sourceReference)
                    || current.quality() != Quality.SOURCE_REPORTED) {
                throw new SalesHistoryFailure(SalesHistoryFailure.Kind.SOURCE_IDENTITY_CONFLICT);
            }
            return new ImportedResult(current.id(), false);
        }
        UUID observationId = UUID.randomUUID();
        history.insertObservation(organization, observationId, kind, store, product, businessDate, timezone,
                sourceId, sourceIdentityId, runId);
        history.insertImportedRevision(organization, observationId, 1, kind, soldQuantity, inStockFlag,
                sourceReference, sourceIdentityId, provenanceRevision, runId, fileId, recordNumber, mappingRevision);
        return new ImportedResult(observationId, true);
    }

    @Transactional(timeout = 30, isolation = Isolation.READ_COMMITTED)
    public CorrectionResult correct(UUID actor, UUID organization, UUID store, ObservationKind kind, UUID observationId,
            int expectedRevision, UUID requestId, Long soldQuantity, Boolean inStockFlag, String sourceReference, String reason) {
        var membership = access.requireStore(actor, organization, store, StoreAction.PREPARE_DATA_IMPORT, true);
        validateCorrection(kind, expectedRevision, requestId, soldQuantity, inStockFlag, sourceReference, reason);
        String normalizedReference = sourceReference.strip();
        String normalizedReason = reason.strip();
        byte[] digest = correctionDigest(observationId, kind, expectedRevision, soldQuantity, inStockFlag,
                normalizedReference, normalizedReason);
        var current = history.byId(organization, observationId, true).orElseThrow(OrganizationUnavailableException::new);
        if (!current.storeId().equals(store) || current.kind() != kind) throw new OrganizationUnavailableException();
        var replay = history.correctionReplay(organization, requestId);
        if (replay.isPresent()) {
            var saved = replay.orElseThrow();
            if (!saved.observationId().equals(observationId) || !MessageDigest.isEqual(saved.requestDigest(), digest)) conflict();
            var revision = history.revision(organization, observationId, saved.revision()).orElseThrow(OrganizationUnavailableException::new);
            return new CorrectionResult(revision, true);
        }
        if (current.revision() != expectedRevision) conflict();
        UUID auditId = audit.securityChangeWithId(actor, organization, "sales-history-observation", observationId,
                "SALES_HISTORY_OBSERVATION_CORRECTED", java.util.Map.of("kind", kind.name(),
                        "supersedesRevision", expectedRevision, "sourceReference", normalizedReference,
                        "requestId", requestId), normalizedReason);
        history.insertCorrection(organization, observationId, expectedRevision + 1, kind, soldQuantity, inStockFlag,
                normalizedReference, current.sourceIdentityId(), expectedRevision, actor, membership.membershipId(),
                requestId, digest, normalizedReason, auditId);
        var corrected = history.revision(organization, observationId, expectedRevision + 1)
                .orElseThrow(OrganizationUnavailableException::new);
        return new CorrectionResult(corrected, false);
    }

    private static boolean sameMeasure(ObservationKind kind, SalesHistoryObservation current, Long quantity, Boolean inStock) {
        return kind == ObservationKind.DAILY_SALES ? java.util.Objects.equals(current.soldQuantity(), quantity)
                && current.inStockFlag() == null : java.util.Objects.equals(current.inStockFlag(), inStock)
                && current.soldQuantity() == null;
    }

    private static void validateRange(LocalDate from, LocalDate to, Instant knownAt, LocalDate afterDate, UUID afterId,
            int limit, Instant now) {
        if (from == null || to == null || from.isAfter(to) || ChronoUnit.DAYS.between(from, to) > MAX_DATE_RANGE_DAYS
                || knownAt != null && knownAt.isAfter(now) || (afterDate == null) != (afterId == null)
                || afterDate != null && (afterDate.isBefore(from) || afterDate.isAfter(to))
                || limit < 1 || limit > MAX_PAGE_SIZE) invalid();
    }

    private static void validateCorrection(ObservationKind kind, int revision, UUID requestId, Long quantity,
            Boolean inStock, String sourceReference, String reason) {
        boolean validMeasure = kind == ObservationKind.DAILY_SALES
                ? quantity != null && quantity >= 0 && inStock == null
                : quantity == null && inStock != null;
        if (kind == null || revision < 1 || revision >= 1_000_000 || requestId == null || !validMeasure
                || sourceReference == null || sourceReference.isBlank() || !sourceReference.equals(sourceReference.strip())
                || sourceReference.length() > 256 || sourceReference.codePoints().anyMatch(Character::isISOControl)
                || reason == null || reason.isBlank() || !reason.equals(reason.strip()) || reason.length() > 500
                || reason.codePoints().anyMatch(Character::isISOControl)) invalid();
    }

    private static byte[] correctionDigest(UUID observation, ObservationKind kind, int expectedRevision,
            Long quantity, Boolean inStock, String sourceReference, String reason) {
        var digest = sha256();
        for (String part : List.of("sales-history-correction-v1", observation.toString(), kind.name(),
                Integer.toString(expectedRevision), quantity == null ? "" : quantity.toString(),
                inStock == null ? "" : inStock.toString(), sourceReference, reason)) {
            byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
            digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
            digest.update(bytes);
        }
        return digest.digest();
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 unavailable", impossible); }
    }

    private static void invalid() { throw new SalesHistoryFailure(SalesHistoryFailure.Kind.INVALID_INPUT); }
    private static void conflict() { throw new SalesHistoryFailure(SalesHistoryFailure.Kind.CONFLICT); }
    private static void staleReference() { throw new SalesHistoryFailure(SalesHistoryFailure.Kind.STALE_REFERENCE); }

    public record ImportedResult(UUID observationId, boolean created) { }
    public record CorrectionResult(SalesHistoryObservation observation, boolean idempotentReplay) { }
    public record ObservationPage(ObservationKind kind, UUID storeId, LocalDate fromDate, LocalDate toDate,
            Instant asKnownAt, List<SalesHistoryObservation> items, boolean hasMore,
            LocalDate nextAfterDate, UUID nextAfterId) { }
}
