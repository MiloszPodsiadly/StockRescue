package com.stockrescue.dataimports.persistence;

import java.util.UUID;
import java.sql.Types;

import com.stockrescue.dataimports.messaging.DataImportActivatedEvent;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class DataImportInboxRepository {
    public record Inbox(byte[] payloadDigest) {
        public Inbox { payloadDigest=payloadDigest.clone(); }
        @Override public byte[] payloadDigest() { return payloadDigest.clone(); }
    }

    private final JdbcClient jdbc;
    public DataImportInboxRepository(JdbcClient jdbc) { this.jdbc=jdbc; }

    public Inbox find(String consumer,UUID eventId) {
        return jdbc.sql("SELECT payload_digest FROM stockrescue.data_import_event_inbox WHERE consumer_name=:consumer AND event_id=:event")
                .param("consumer",consumer).param("event",eventId)
                .query((row,index)->new Inbox(row.getBytes("payload_digest"))).optional().orElse(null);
    }

    public boolean belongsToCommittedActivation(String payload,DataImportActivatedEvent event) {
        return jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM stockrescue.data_import_outbox_event e
                    JOIN stockrescue.data_import_run r ON r.org_id=e.org_id AND r.id=e.run_id
                    JOIN stockrescue.data_import_activation_outcome o ON o.org_id=r.org_id AND o.run_id=r.id
                    WHERE e.id=:event AND e.org_id=:org AND e.run_id=:run AND e.event_type='ImportActivated'
                        AND e.schema_version=1 AND e.payload=CAST(:payload AS jsonb)
                        AND r.status=CASE WHEN r.dataset_type='OPENING_STOCK' THEN 'RECONCILED' ELSE 'COMMITTED' END
                        AND r.dataset_type=:dataset AND r.store_id IS NOT DISTINCT FROM :store
                        AND r.source_record_count=:rows AND r.version=:version AND r.preview_digest=decode(:preview,'hex')
                        AND o.preview_digest=r.preview_digest AND o.audit_entry_id=:causation
                        AND o.scope_digest IS NOT DISTINCT FROM CASE WHEN :scope IS NULL THEN NULL ELSE decode(:scope,'hex') END
                        AND ((r.dataset_type='OPENING_STOCK' AND EXISTS (
                                SELECT 1 FROM stockrescue.data_import_manifest m
                                WHERE m.org_id=r.org_id AND m.run_id=r.id AND m.id=:manifest
                                    AND m.preview_digest=r.preview_digest AND m.scope_digest=o.scope_digest))
                            OR (r.dataset_type<>'OPENING_STOCK' AND EXISTS (
                                SELECT 1 FROM stockrescue.data_import_preview_manifest m
                                WHERE m.org_id=r.org_id AND m.run_id=r.id AND m.id=:manifest
                                    AND m.preview_digest=r.preview_digest)))
                )
                """).param("manifest",event.data().manifestId()).param("event",event.eventId())
                .param("org",event.tenantId()).param("run",event.aggregateId()).param("payload",payload)
                .param("dataset",event.data().dataset()).param("store",event.data().storeId(),Types.OTHER)
                .param("rows",event.data().acceptedRowCount()).param("version",event.aggregateVersion())
                .param("preview",event.data().previewSha256()).param("causation",event.causationId())
                .param("scope",event.data().scopeSha256(),Types.VARCHAR).query(Boolean.class).single();
    }

    public boolean insert(String consumer,DataImportActivatedEvent event,byte[] payloadDigest) {
        return jdbc.sql("""
                INSERT INTO stockrescue.data_import_event_inbox(consumer_name,event_id,org_id,run_id,aggregate_version,payload_digest)
                VALUES (:consumer,:event,:org,:run,:version,:digest) ON CONFLICT DO NOTHING
                """).param("consumer",consumer).param("event",event.eventId()).param("org",event.tenantId())
                .param("run",event.aggregateId()).param("version",event.aggregateVersion()).param("digest",payloadDigest)
                .update()==1;
    }
}
