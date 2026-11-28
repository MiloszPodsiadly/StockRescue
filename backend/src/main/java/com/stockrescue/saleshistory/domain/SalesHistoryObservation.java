package com.stockrescue.saleshistory.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

public record SalesHistoryObservation(UUID id, UUID organizationId, ObservationKind kind, UUID storeId,
        UUID productId, LocalDate businessDate, String storeTimezone, UUID sourceId, UUID sourceIdentityId,
        int revision, Long soldQuantity, Boolean inStockFlag, String sourceReference, Quality quality,
        Instant knownAt, Integer supersedesRevision, UUID correctedByUserId, String correctionReason,
        int sourceProvenanceRevision, UUID sourceRunId, UUID sourceFileId, Integer sourceRecordNumber,
        Integer sourceMappingRevision, int sourceSchemaVersion, String sourceRawSha256,
        String sourceNormalizedSha256) {
    public enum Quality { SOURCE_REPORTED, CORRECTED }
}
