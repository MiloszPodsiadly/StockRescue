package com.stockrescue.dataimports.messaging;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.UUID;

import com.stockrescue.dataimports.persistence.DataImportOutboxRepository.OutboxEvent;
import com.stockrescue.platform.correlation.CorrelationIds;
import tools.jackson.core.JacksonException;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

@Component
public class DataImportEventCodec {
    public static final String EVENT_TYPE="ImportActivated";
    private static final String AGGREGATE_TYPE="DATA_IMPORT_RUN";
    private static final Set<String> ENVELOPE=Set.of("eventId","eventType","schemaVersion","occurredAt","tenantId",
            "aggregateType","aggregateId","aggregateVersion","correlationId","causationId","dataClassification","data");
    private static final Set<String> DATA=Set.of("activationId","dataset","storeId","manifestId","acceptedRowCount",
            "previewSha256","scopeSha256");
    private static final Set<String> DATASETS=Set.of("STORES","PRODUCTS","LOTS","OPENING_STOCK","DAILY_SALES","AVAILABILITY");
    private static final JsonFactory STRICT_JSON=JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

    private final ObjectMapper json;
    public DataImportEventCodec(ObjectMapper json) { this.json=json; }

    public String encode(DataImportActivatedEvent event) {
        String payload=json.writeValueAsString(event);
        decode(payload);
        return payload;
    }

    public DataImportActivatedEvent decode(String payload) {
        final JsonNode root=readStrict(payload);
        requireObject(root,ENVELOPE);
        if(intValue(root.get("schemaVersion"))!=1) throw failure("UNSUPPORTED_SCHEMA_VERSION");
        if(!text(root.get("eventType")).equals(EVENT_TYPE)) throw failure("UNSUPPORTED_EVENT_TYPE");
        if(!text(root.get("aggregateType")).equals(AGGREGATE_TYPE)
                || !text(root.get("dataClassification")).equals("INTERNAL")) throw failure("MALFORMED_EVENT");
        Instant occurredAt;
        try { occurredAt=Instant.parse(text(root.get("occurredAt"))); }
        catch(DateTimeParseException invalid) { throw failure("MALFORMED_EVENT"); }
        UUID eventId=uuid(root.get("eventId")),tenant=uuid(root.get("tenantId")),run=uuid(root.get("aggregateId"));
        long version=longValue(root.get("aggregateVersion"));
        if(version<1) throw failure("MALFORMED_EVENT");
        String correlation=nullableText(root.get("correlationId"));
        if(correlation!=null&&!CorrelationIds.isValid(correlation)) throw failure("MALFORMED_EVENT");
        UUID causation=uuid(root.get("causationId"));
        JsonNode data=root.get("data");requireObject(data,DATA);
        UUID activation=uuid(data.get("activationId")),manifest=uuid(data.get("manifestId"));
        String dataset=text(data.get("dataset"));
        if(!DATASETS.contains(dataset)) throw failure("MALFORMED_EVENT");
        UUID store=nullableUuid(data.get("storeId"));
        int accepted=intValue(data.get("acceptedRowCount"));
        if(accepted<1||accepted>100000) throw failure("MALFORMED_EVENT");
        String preview=digest(data.get("previewSha256"));
        String scope=nullableDigest(data.get("scopeSha256"));
        boolean opening=dataset.equals("OPENING_STOCK");
        boolean storeScoped=Set.of("LOTS","OPENING_STOCK","DAILY_SALES","AVAILABILITY").contains(dataset);
        if(opening&&(scope==null||store==null)||!opening&&scope!=null||storeScoped!=(store!=null))
            throw failure("MALFORMED_EVENT");
        return new DataImportActivatedEvent(eventId,EVENT_TYPE,1,occurredAt,tenant,AGGREGATE_TYPE,run,version,
                correlation,causation,"INTERNAL",new DataImportActivatedEvent.Data(activation,dataset,store,
                manifest,accepted,preview,scope));
    }

    public DataImportActivatedEvent fromOutbox(OutboxEvent row) {
        DataImportActivatedEvent event;
        try { event=decode(row.payload()); }
        catch(DataImportEventContractException malformed) { throw failure("OUTBOX_CONTRACT_INVALID"); }
        if(!event.eventId().equals(row.id())||!event.tenantId().equals(row.organizationId())
                ||!event.aggregateId().equals(row.runId())||!event.eventType().equals(row.eventType())
                ||event.schemaVersion()!=row.schemaVersion()
                ||!java.util.Objects.equals(event.correlationId(),row.correlationId()))
            throw failure("OUTBOX_CONTRACT_INVALID");
        return event;
    }

    public UUID eventIdOrNull(String payload) {
        try { return uuid(readStrict(payload).get("eventId")); }
        catch(DataImportEventContractException invalid) { return null; }
    }

    public String eventType(String payload) {
        JsonNode root=readStrict(payload);
        if(!root.isObject()||!root.path("eventType").isString()||root.path("eventType").stringValue().isBlank())
            throw failure("MALFORMED_EVENT");
        return root.path("eventType").stringValue();
    }

    public boolean supportsEventType(String eventType) { return EVENT_TYPE.equals(eventType); }

    private JsonNode readStrict(String payload) {
        if(payload==null) throw failure("MALFORMED_EVENT");
        try(var parser=STRICT_JSON.createParser(ObjectReadContext.empty(),new java.io.StringReader(payload))) {
            JsonNode root=json.readTree(parser);
            if(root==null||parser.nextToken()!=null) throw failure("MALFORMED_EVENT");
            return root;
        } catch(JacksonException malformed) { throw failure("MALFORMED_EVENT"); }
    }

    private static void requireObject(JsonNode node,Set<String> fields) {
        if(node==null||!node.isObject()||node.size()!=fields.size()) throw failure("MALFORMED_EVENT");
        for(String name:node.propertyNames()) if(!fields.contains(name)) throw failure("MALFORMED_EVENT");
        for(String name:fields) if(!node.has(name)) throw failure("MALFORMED_EVENT");
    }
    private static UUID uuid(JsonNode node) {
        try {
            String value=text(node);UUID id=UUID.fromString(value);
            if(!id.toString().equals(value)) throw failure("MALFORMED_EVENT");
            return id;
        } catch(IllegalArgumentException invalid) { throw failure("MALFORMED_EVENT"); }
    }
    private static UUID nullableUuid(JsonNode node) { return node!=null&&node.isNull()?null:uuid(node); }
    private static String digest(JsonNode node) {
        String value=text(node);
        if(!value.matches("[0-9a-f]{64}")) throw failure("MALFORMED_EVENT");
        return value;
    }
    private static String nullableDigest(JsonNode node) { return node!=null&&node.isNull()?null:digest(node); }
    private static String nullableText(JsonNode node) {
        if(node==null||!node.isNull()&&!node.isString()) throw failure("MALFORMED_EVENT");
        return node.isNull()?null:node.stringValue();
    }
    private static String text(JsonNode node) {
        if(node==null||!node.isString()||node.stringValue().isBlank()) throw failure("MALFORMED_EVENT");
        return node.stringValue();
    }
    private static long longValue(JsonNode node) {
        if(node==null||!node.isIntegralNumber()||!node.canConvertToLong()) throw failure("MALFORMED_EVENT");
        return node.longValue();
    }
    private static int intValue(JsonNode node) {
        long value=longValue(node);
        if(value<Integer.MIN_VALUE||value>Integer.MAX_VALUE) throw failure("MALFORMED_EVENT");
        return (int)value;
    }
    private static DataImportEventContractException failure(String code) { return new DataImportEventContractException(code); }
}
