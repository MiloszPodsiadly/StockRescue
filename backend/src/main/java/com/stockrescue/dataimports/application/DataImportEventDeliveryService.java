package com.stockrescue.dataimports.application;

import java.time.Instant;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;
import java.util.HexFormat;
import java.util.Map;

import com.stockrescue.access.application.AccessPolicy;
import com.stockrescue.access.application.EffectivePermissions.OrganizationAction;
import com.stockrescue.access.application.EffectivePermissions.StoreAction;
import com.stockrescue.access.application.OrganizationUnavailableException;
import com.stockrescue.dataimports.domain.ImportDataset;
import com.stockrescue.dataimports.persistence.DataImportOutboxRepository;
import com.stockrescue.dataimports.persistence.DataImportOutboxRepository.OutboxEvent;
import com.stockrescue.dataimports.persistence.DataImportOutboxRepository.RedriveRequestRecord;
import com.stockrescue.dataimports.persistence.ImportRunRepository;
import com.stockrescue.dataimports.messaging.DataImportEventCodec;
import com.stockrescue.platform.audit.AuditWriter;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DataImportEventDeliveryService {
    @Schema(name="DataImportEventDelivery")
    public record DeliveryView(UUID runId,UUID eventId,String sourceFingerprint,String businessStatus,String deliveryStatus,
            int attemptCount,long claimVersion,Instant nextAttemptAt,Instant publishedAt,Instant parkedAt,String lastErrorCode) { }
    public record RedriveRequest(UUID requestId,long expectedClaimVersion,int expectedAttemptCount,String sourceFingerprint,
            String reason,String evidenceReference) { }
    @Schema(name="DataImportEventRedriveResult")
    public record RedriveResult(UUID requestId,UUID eventId,String state,String sourceFingerprint,long claimVersion,
            int attemptCount,Instant nextAttemptAt,Instant publishedAt,String lastErrorCode) { }

    private final AccessPolicy access;
    private final ImportRunRepository runs;
    private final DataImportOutboxRepository outbox;
    private final DataImportEventCodec codec;
    private final AuditWriter audit;
    private final ImportRunActionPolicy actions;

    public DataImportEventDeliveryService(AccessPolicy access,ImportRunRepository runs,DataImportOutboxRepository outbox,
            DataImportEventCodec codec,AuditWriter audit, ImportRunActionPolicy actions) {
        this.access=access;this.runs=runs;this.outbox=outbox;this.codec=codec;this.audit=audit;this.actions=actions;
    }

    @Transactional(readOnly=true)
    public DeliveryView inspect(UUID actor,UUID organization,UUID runId) {
        var run=runs.find(organization,runId).orElseThrow(OrganizationUnavailableException::new);
        if(run.dataset()==ImportDataset.LOTS||run.dataset()==ImportDataset.OPENING_STOCK
                ||run.dataset()==ImportDataset.DAILY_SALES||run.dataset()==ImportDataset.AVAILABILITY) {
            access.requireStore(actor,organization,run.storeId(),StoreAction.READ_STORE,false);
        } else {
            access.requireOrganizationAction(actor,organization,OrganizationAction.MANAGE_DATA_IMPORTS,false);
        }
        var status=outbox.status(organization,runId);
        return status==null?new DeliveryView(runId,null,null,run.status().name(),"NOT_CREATED",0,0,null,null,null,null)
                :new DeliveryView(runId,status.eventId(),status.state().equals("PARKED")?status.sourceFingerprint():null,
                        run.status().name(),status.state(),status.attemptCount(),status.claimVersion(),status.nextAttemptAt(),
                        status.publishedAt(),status.parkedAt(),status.lastErrorCode());
    }

    @Transactional
    public RedriveResult redrive(UUID actor,UUID organization,UUID runId,RedriveRequest request) {
        if(request==null||request.requestId()==null||request.expectedClaimVersion()<0||request.expectedAttemptCount()<0
                ||request.sourceFingerprint()==null||!request.sourceFingerprint().matches("[0-9a-f]{64}")) conflict();
        String reason=evidence(request.reason(),500),reference=evidence(request.evidenceReference(),256);
        var administrator=access.requireAdmin(actor,organization,true);
        var run=runs.find(organization,runId).orElseThrow(OrganizationUnavailableException::new);
        byte[] fingerprint=requestFingerprint(organization,runId,actor,request,reason,reference);
        outbox.lockRedriveRequestScope(organization,actor,request.requestId());
        RedriveRequestRecord previous=outbox.findRedriveRequest(organization,actor,request.requestId());
        if(previous!=null) {
            if(!MessageDigest.isEqual(previous.requestFingerprint(),fingerprint)) conflict();
            return result(previous,outbox.status(organization,runId));
        }
        actions.require(actor, organization, runId, ImportRunActionPolicy.Action.REDRIVE_EVENT);
        OutboxEvent parked=outbox.lockParked(organization,runId);
        if(parked==null) throw new OrganizationUnavailableException();
        String source=fingerprint(parked.payload());
        if(request.expectedClaimVersion()!=parked.claimVersion()||request.expectedAttemptCount()!=parked.attemptCount()
                ||!MessageDigest.isEqual(request.sourceFingerprint().getBytes(StandardCharsets.US_ASCII),source.getBytes(StandardCharsets.US_ASCII)))
            conflict();
        try { codec.fromOutbox(parked); }
        catch(com.stockrescue.dataimports.messaging.DataImportEventContractException stillInvalid) { conflict(); }
        UUID auditId=audit.securityChangeWithId(actor,organization,"data-import-outbox-event",parked.id(),
                "IMPORT_OUTBOX_REDRIVE_REQUESTED",Map.of("runId",runId,"requestId",request.requestId(),
                        "sourceFingerprint",source,"claimVersion",parked.claimVersion(),
                        "attemptCount",parked.attemptCount(),"evidenceReference",reference),reason);
        RedriveRequestRecord created=outbox.insertRedriveRequest(UUID.randomUUID(),parked,actor,administrator.membershipId(),
                request.requestId(),fingerprint,source,reason,reference,auditId);
        if(!outbox.unpark(parked,created.id())) conflict();
        return result(created,outbox.status(organization,runId));
    }

    private static RedriveResult result(RedriveRequestRecord request,DataImportOutboxRepository.DeliveryStatus status) {
        return new RedriveResult(request.requestId(),request.eventId(),status==null?"QUEUED":status.state(),
                request.sourceFingerprint(),status==null?request.sourceClaimVersion():status.claimVersion(),
                status==null?request.sourceAttemptCount():status.attemptCount(),status==null?null:status.nextAttemptAt(),
                status==null?null:status.publishedAt(),status==null?null:status.lastErrorCode());
    }

    private static byte[] requestFingerprint(UUID organization,UUID run,UUID actor,RedriveRequest request,
            String reason,String reference) {
        try {
            var digest=MessageDigest.getInstance("SHA-256");
            for(Object value:new Object[]{organization,run,actor,request.requestId(),request.expectedClaimVersion(),
                    request.expectedAttemptCount(),request.sourceFingerprint(),reason,reference}) {
                byte[] bytes=String.valueOf(value).getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());digest.update(bytes);
            }
            return digest.digest();
        } catch(NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static String fingerprint(String payload) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload.getBytes(StandardCharsets.UTF_8))); }
        catch(NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static String evidence(String value,int maximum) {
        if(value==null) conflict();
        String normalized=value.trim();
        if(normalized.isEmpty()||normalized.length()>maximum||normalized.codePoints().anyMatch(Character::isISOControl)) conflict();
        return normalized;
    }

    private static void conflict() {
        throw new ImportFailure(ImportFailure.Kind.CONFLICT);
    }
}
