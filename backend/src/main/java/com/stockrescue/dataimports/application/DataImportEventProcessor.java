package com.stockrescue.dataimports.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

import com.stockrescue.dataimports.messaging.DataImportActivatedEvent;
import com.stockrescue.dataimports.messaging.DataImportEventCodec;
import com.stockrescue.dataimports.messaging.DataImportEventContractException;
import com.stockrescue.dataimports.persistence.DataImportInboxRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DataImportEventProcessor {
    public enum Outcome { APPLIED, DUPLICATE }
    private final DataImportEventCodec codec;
    private final DataImportInboxRepository inbox;
    private final String consumer;

    public DataImportEventProcessor(DataImportEventCodec codec,DataImportInboxRepository inbox,
            @Value("${stockrescue.inventory.messaging.consumer-name}") String consumer) {
        this.codec=codec;this.inbox=inbox;this.consumer=consumer;
    }

    @Transactional
    public Outcome process(String payload) {
        DataImportActivatedEvent event=codec.decode(payload);
        byte[] digest=sha256(payload);
        var previous=inbox.find(consumer,event.eventId());
        if(previous!=null) {
            if(!MessageDigest.isEqual(previous.payloadDigest(),digest)) throw failure("DUPLICATE_PAYLOAD_MISMATCH");
            return Outcome.DUPLICATE;
        }
        if(!inbox.belongsToCommittedActivation(payload,event)) throw failure("TENANT_OR_AGGREGATE_MISMATCH");
        if(inbox.insert(consumer,event,digest)) return Outcome.APPLIED;
        previous=inbox.find(consumer,event.eventId());
        if(previous==null||!MessageDigest.isEqual(previous.payloadDigest(),digest)) throw failure("DUPLICATE_PAYLOAD_MISMATCH");
        return Outcome.DUPLICATE;
    }

    private static byte[] sha256(String payload) {
        try { return MessageDigest.getInstance("SHA-256").digest(payload.getBytes(StandardCharsets.UTF_8)); }
        catch(NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static DataImportEventContractException failure(String code) {
        return new DataImportEventContractException(code);
    }
}
