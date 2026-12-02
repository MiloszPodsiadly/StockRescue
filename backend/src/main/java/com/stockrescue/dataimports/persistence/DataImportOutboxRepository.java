package com.stockrescue.dataimports.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class DataImportOutboxRepository {
    public record OutboxEvent(UUID id,UUID organizationId,UUID runId,String eventType,int schemaVersion,String payload,
            String correlationId,Instant occurredAt,UUID leaseOwner,long claimVersion,int attemptCount,Instant leaseUntil) { }
    public record DeliveryStatus(UUID eventId,String sourceFingerprint,String state,int attemptCount,long claimVersion,
            Instant nextAttemptAt,Instant publishedAt,Instant parkedAt,String lastErrorCode) { }
    public record RedriveRequestRecord(UUID id,UUID eventId,UUID requestId,byte[] requestFingerprint,
            long sourceClaimVersion,int sourceAttemptCount,String sourceFingerprint,Instant recordedAt) {
        public RedriveRequestRecord { requestFingerprint=requestFingerprint.clone(); }
        @Override public byte[] requestFingerprint() { return requestFingerprint.clone(); }
    }

    private final JdbcClient jdbc;
    public DataImportOutboxRepository(JdbcClient jdbc) { this.jdbc=jdbc; }

    @Transactional
    public List<OutboxEvent> claimDue(UUID owner,int limit,Duration lease) {
        if(limit<1||limit>5||lease.isNegative()||lease.isZero()||lease.compareTo(Duration.ofMinutes(5))>0)
            throw new IllegalArgumentException("A positive bounded import-event claim is required");
        return jdbc.sql("""
                WITH due AS (
                    SELECT d.event_id FROM stockrescue.data_import_outbox_delivery d
                    JOIN stockrescue.data_import_outbox_event e ON e.id=d.event_id
                    WHERE d.published_at IS NULL AND d.parked_at IS NULL AND d.next_attempt_at<=clock_timestamp()
                      AND (d.lease_until IS NULL OR d.lease_until<=clock_timestamp())
                    ORDER BY e.recorded_at,e.id LIMIT :limit FOR UPDATE OF d SKIP LOCKED
                ), claimed AS (
                    UPDATE stockrescue.data_import_outbox_delivery d
                    SET lease_owner=:owner,lease_until=clock_timestamp()+(:leaseMillis*interval '1 millisecond'),
                        claim_version=d.claim_version+1,attempt_count=d.attempt_count+1
                    FROM due WHERE d.event_id=due.event_id
                    RETURNING d.event_id,d.lease_owner,d.claim_version,d.attempt_count,d.lease_until
                )
                SELECT e.id,e.org_id,e.run_id,e.event_type,e.schema_version,e.payload::text AS payload,e.correlation_id,
                    e.recorded_at AS occurred_at,c.lease_owner,c.claim_version,c.attempt_count,c.lease_until
                FROM claimed c JOIN stockrescue.data_import_outbox_event e ON e.id=c.event_id
                ORDER BY e.recorded_at,e.id
                """).param("owner",owner).param("limit",limit).param("leaseMillis",lease.toMillis())
                .query(this::event).list();
    }

    @Transactional
    public boolean markPublished(OutboxEvent claim) {
        return jdbc.sql("""
                UPDATE stockrescue.data_import_outbox_delivery
                SET published_at=clock_timestamp(),lease_owner=NULL,lease_until=NULL,last_error_code=NULL
                WHERE event_id=:event AND lease_owner=:owner AND claim_version=:version AND lease_until>clock_timestamp()
                    AND published_at IS NULL AND parked_at IS NULL
                """).param("event",claim.id()).param("owner",claim.leaseOwner()).param("version",claim.claimVersion())
                .update()==1;
    }

    @Transactional
    public boolean scheduleRetry(OutboxEvent claim,String code,Duration delay) {
        if(code==null||!code.matches("[A-Z][A-Z0-9_]{0,63}")||delay.isNegative()||delay.isZero()
                ||delay.compareTo(Duration.ofMinutes(5))>0) throw new IllegalArgumentException("Import retry is outside its bound");
        return jdbc.sql("""
                UPDATE stockrescue.data_import_outbox_delivery
                SET next_attempt_at=clock_timestamp()+(:delayMillis*interval '1 millisecond'),lease_owner=NULL,
                    lease_until=NULL,last_error_code=:code,last_error_at=clock_timestamp()
                WHERE event_id=:event AND lease_owner=:owner AND claim_version=:version AND lease_until>clock_timestamp()
                    AND published_at IS NULL AND parked_at IS NULL
                """).param("delayMillis",delay.toMillis()).param("code",code).param("event",claim.id())
                .param("owner",claim.leaseOwner()).param("version",claim.claimVersion()).update()==1;
    }

    @Transactional
    public boolean park(OutboxEvent claim,String code) {
        if(code==null||!code.matches("[A-Z][A-Z0-9_]{0,63}")) throw new IllegalArgumentException("Invalid import event error code");
        return jdbc.sql("""
                UPDATE stockrescue.data_import_outbox_delivery
                SET parked_at=clock_timestamp(),lease_owner=NULL,lease_until=NULL,last_error_code=:code,last_error_at=clock_timestamp()
                WHERE event_id=:event AND lease_owner=:owner AND claim_version=:version AND lease_until>clock_timestamp()
                    AND published_at IS NULL AND parked_at IS NULL
                """).param("code",code).param("event",claim.id()).param("owner",claim.leaseOwner())
                .param("version",claim.claimVersion()).update()==1;
    }

    public OutboxEvent find(UUID eventId) {
        return jdbc.sql("""
                SELECT e.id,e.org_id,e.run_id,e.event_type,e.schema_version,e.payload::text AS payload,e.correlation_id,
                    e.recorded_at AS occurred_at,d.lease_owner,d.claim_version,d.attempt_count,d.lease_until
                FROM stockrescue.data_import_outbox_event e
                JOIN stockrescue.data_import_outbox_delivery d ON d.event_id=e.id WHERE e.id=:event
                """).param("event",eventId).query(this::event).optional().orElse(null);
    }

    public DeliveryStatus status(UUID organizationId,UUID runId) {
        return jdbc.sql("""
                SELECT e.id,e.payload::text AS payload,d.attempt_count,d.claim_version,d.next_attempt_at,d.published_at,
                    d.parked_at,d.last_error_code,d.lease_owner,d.lease_until
                FROM stockrescue.data_import_outbox_delivery d
                JOIN stockrescue.data_import_outbox_event e ON e.id=d.event_id
                WHERE e.org_id=:org AND e.run_id=:run
                """).param("org",organizationId).param("run",runId)
                .query((row,index)->status(row)).optional().orElse(null);
    }

    @Transactional
    public OutboxEvent lockParked(UUID organizationId,UUID runId) {
        return jdbc.sql("""
                SELECT e.id,e.org_id,e.run_id,e.event_type,e.schema_version,e.payload::text AS payload,e.correlation_id,
                    e.recorded_at AS occurred_at,d.lease_owner,d.claim_version,d.attempt_count,d.lease_until
                FROM stockrescue.data_import_outbox_event e
                JOIN stockrescue.data_import_outbox_delivery d ON d.event_id=e.id
                WHERE e.org_id=:org AND e.run_id=:run AND d.parked_at IS NOT NULL AND d.published_at IS NULL
                FOR UPDATE OF d
                """).param("org",organizationId).param("run",runId).query(this::event).optional().orElse(null);
    }

    @Transactional
    public void lockRedriveRequestScope(UUID organizationId,UUID actorId,UUID requestId) {
        String key=organizationId+":"+actorId+":"+requestId;
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key,72051))").param("key",key)
                .query((row,index)->Boolean.TRUE).single();
    }

    public RedriveRequestRecord findRedriveRequest(UUID organizationId,UUID actorId,UUID requestId) {
        return jdbc.sql("""
                SELECT id,event_id,request_id,request_fingerprint,source_claim_version,source_attempt_count,
                    encode(source_fingerprint,'hex') AS source_fingerprint,recorded_at
                FROM stockrescue.data_import_outbox_redrive_request
                WHERE org_id=:org AND actor_user_id=:actor AND request_id=:request
                """).param("org",organizationId).param("actor",actorId).param("request",requestId)
                .query((row,index)->new RedriveRequestRecord(row.getObject("id",UUID.class),row.getObject("event_id",UUID.class),
                        row.getObject("request_id",UUID.class),row.getBytes("request_fingerprint"),
                        row.getLong("source_claim_version"),row.getInt("source_attempt_count"),row.getString("source_fingerprint"),
                        row.getTimestamp("recorded_at").toInstant())).optional().orElse(null);
    }

    @Transactional
    public RedriveRequestRecord insertRedriveRequest(UUID id,OutboxEvent parked,UUID actor,UUID membership,UUID requestId,
            byte[] requestFingerprint,String sourceFingerprint,String reason,String evidenceReference,UUID auditEntry) {
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_outbox_redrive_request(id,org_id,run_id,event_id,actor_user_id,
                    membership_id,request_id,request_fingerprint,source_fingerprint,source_claim_version,
                    source_attempt_count,reason,evidence_reference,audit_entry_id)
                VALUES (:id,:org,:run,:event,:actor,:membership,:request,:requestFingerprint,decode(:source,'hex'),
                    :claim,:attempts,:reason,:evidence,:audit)
                """).param("id",id).param("org",parked.organizationId()).param("run",parked.runId())
                .param("event",parked.id()).param("actor",actor).param("membership",membership).param("request",requestId)
                .param("requestFingerprint",requestFingerprint).param("source",sourceFingerprint)
                .param("claim",parked.claimVersion()).param("attempts",parked.attemptCount()).param("reason",reason)
                .param("evidence",evidenceReference).param("audit",auditEntry).update();
        return findRedriveRequest(parked.organizationId(),actor,requestId);
    }

    @Transactional
    public boolean unpark(OutboxEvent parked,UUID redriveRequest) {
        return jdbc.sql("""
                UPDATE stockrescue.data_import_outbox_delivery
                SET parked_at=NULL,next_attempt_at=clock_timestamp(),last_error_code=NULL,last_error_at=NULL,
                    redrive_request_id=:request
                WHERE event_id=:event AND org_id=:org AND run_id=:run AND parked_at IS NOT NULL AND published_at IS NULL
                    AND claim_version=:claim AND attempt_count=:attempts
                """).param("request",redriveRequest).param("event",parked.id()).param("org",parked.organizationId())
                .param("run",parked.runId()).param("claim",parked.claimVersion()).param("attempts",parked.attemptCount())
                .update()==1;
    }

    public long pendingCount() {
        return jdbc.sql("SELECT count(*) FROM stockrescue.data_import_outbox_delivery WHERE published_at IS NULL AND parked_at IS NULL")
                .query(Long.class).single();
    }

    public long parkedCount() {
        return jdbc.sql("SELECT count(*) FROM stockrescue.data_import_outbox_delivery WHERE parked_at IS NOT NULL")
                .query(Long.class).single();
    }

    public long totalAttempts() {
        return jdbc.sql("SELECT coalesce(sum(attempt_count),0) FROM stockrescue.data_import_outbox_delivery")
                .query(Long.class).single();
    }

    public double oldestPendingSeconds() {
        return jdbc.sql("""
                SELECT coalesce(greatest(extract(epoch FROM clock_timestamp()-min(e.recorded_at)),0),0)
                FROM stockrescue.data_import_outbox_delivery d
                JOIN stockrescue.data_import_outbox_event e ON e.id=d.event_id
                WHERE d.published_at IS NULL AND d.parked_at IS NULL
                """).query(Double.class).single();
    }

    private OutboxEvent event(ResultSet row,int index) throws SQLException {
        return new OutboxEvent(row.getObject("id",UUID.class),row.getObject("org_id",UUID.class),
                row.getObject("run_id",UUID.class),row.getString("event_type"),row.getInt("schema_version"),
                row.getString("payload"),row.getString("correlation_id"),row.getTimestamp("occurred_at").toInstant(),
                row.getObject("lease_owner",UUID.class),row.getLong("claim_version"),row.getInt("attempt_count"),
                row.getTimestamp("lease_until")==null?null:row.getTimestamp("lease_until").toInstant());
    }

    private static DeliveryStatus status(ResultSet row) throws SQLException {
        var published=row.getTimestamp("published_at");var parked=row.getTimestamp("parked_at");
        var owner=row.getObject("lease_owner",UUID.class);var lease=row.getTimestamp("lease_until");
        String state=published!=null?"PUBLISHED":parked!=null?"PARKED":owner!=null?"IN_FLIGHT":
                row.getInt("attempt_count")>0?"RETRYING":"PENDING";
        return new DeliveryStatus(row.getObject("id",UUID.class),fingerprint(row.getString("payload")),
                state,row.getInt("attempt_count"),row.getLong("claim_version"),
                row.getTimestamp("next_attempt_at").toInstant(),published==null?null:published.toInstant(),
                parked==null?null:parked.toInstant(),row.getString("last_error_code"));
    }

    private static String fingerprint(String payload) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload.getBytes(StandardCharsets.UTF_8))); }
        catch(NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
