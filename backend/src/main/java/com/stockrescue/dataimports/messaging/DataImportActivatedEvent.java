package com.stockrescue.dataimports.messaging;

import java.time.Instant;
import java.util.UUID;

public record DataImportActivatedEvent(UUID eventId,String eventType,int schemaVersion,Instant occurredAt,
        UUID tenantId,String aggregateType,UUID aggregateId,long aggregateVersion,String correlationId,
        UUID causationId,String dataClassification,Data data) {
    public record Data(UUID activationId,String dataset,UUID storeId,UUID manifestId,int acceptedRowCount,
            String previewSha256,String scopeSha256) { }
}
