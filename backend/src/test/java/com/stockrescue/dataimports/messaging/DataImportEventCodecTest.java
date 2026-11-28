package com.stockrescue.dataimports.messaging;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DataImportEventCodecTest {
    private final DataImportEventCodec codec=new DataImportEventCodec(new ObjectMapper());

    @Test
    void acceptsTheVersionedOpeningActivationFixtureWithoutSourceRows() throws Exception {
        String payload=fixture("valid-import-activated.json");
        var event=codec.decode(payload);

        assertThat(event.eventType()).isEqualTo("ImportActivated");
        assertThat(event.aggregateType()).isEqualTo("DATA_IMPORT_RUN");
        assertThat(event.data().dataset()).isEqualTo("OPENING_STOCK");
        assertThat(event.data().acceptedRowCount()).isEqualTo(128);
        assertThat(payload).doesNotContain("sourceReference","rawRows","fileContent","password","email");
    }

    @Test
    void rejectsUnsupportedVersionsUnexpectedFieldsAndMalformedTenantIdentity() throws Exception {
        String valid=fixture("valid-import-activated.json");
        assertThatThrownBy(()->codec.decode(valid.replace("\"schemaVersion\": 1","\"schemaVersion\": 2")))
                .isInstanceOf(DataImportEventContractException.class)
                .extracting("code").isEqualTo("UNSUPPORTED_SCHEMA_VERSION");
        assertThatThrownBy(()->codec.decode(valid.replace("\"acceptedRowCount\": 128",
                "\"acceptedRowCount\": 128, \"rawRows\": []")))
                .isInstanceOf(DataImportEventContractException.class);
        assertThatThrownBy(()->codec.decode(valid.replace("c9045a49-5f40-494d-a92e-b3f84d3798ca",
                "not-a-tenant"))).isInstanceOf(DataImportEventContractException.class);
    }

    @Test
    void preservesNullableCorrelationAndRejectsDuplicateJsonKeys() throws Exception {
        String valid=fixture("valid-import-activated.json").replace("\"import-cutover-2026-11-27\"","null");
        assertThat(codec.decode(valid).correlationId()).isNull();
        assertThatThrownBy(()->codec.decode(valid.replace("\"schemaVersion\": 1,",
                "\"schemaVersion\": 1, \"schemaVersion\": 1,")))
                .isInstanceOf(DataImportEventContractException.class);
    }

    @Test
    void partitionIdentityUsesTenantAndRunAggregate() throws Exception {
        var event=codec.decode(fixture("valid-import-activated.json"));
        assertThat(event.aggregateId()).isEqualTo(UUID.fromString("b934bed5-2ed5-417a-aa20-0e64daec0a34"));
        assertThat(event.tenantId()).isNotEqualTo(event.aggregateId());
    }

    private static String fixture(String name) throws Exception {
        try(var input=DataImportEventCodecTest.class.getResourceAsStream("/contracts/events/v1/fixtures/"+name)) {
            if(input==null) throw new IllegalStateException("Import event fixture is missing: "+name);
            return new String(input.readAllBytes(),StandardCharsets.UTF_8);
        }
    }
}
