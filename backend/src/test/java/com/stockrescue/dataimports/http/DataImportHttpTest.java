package com.stockrescue.dataimports.http;

import java.io.ByteArrayInputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.stockrescue.catalog.application.FoodSafetyProductClassificationConfirmation.ProductProfile;
import com.stockrescue.catalog.application.FoodSafetyProductClassificationConfirmation.SourceType;
import com.stockrescue.catalog.application.FoodSafetyProductClassificationConfirmationService;
import com.stockrescue.catalog.application.FoodSafetyProductClassificationConfirmationSubmission;
import com.stockrescue.catalog.application.ProductData;
import com.stockrescue.catalog.application.ProductService;
import com.stockrescue.catalog.domain.CatalogFailure;
import com.stockrescue.catalog.domain.ProductCategory;
import com.stockrescue.dataimports.application.DataImportEventProcessor;
import com.stockrescue.dataimports.messaging.DataImportEventCodec;
import com.stockrescue.dataimports.persistence.DataImportOutboxRepository;
import com.stockrescue.inventory.messaging.InventoryOutboxRelay;
import com.stockrescue.inventory.messaging.InventoryMessagingMetrics;
import com.stockrescue.support.InfrastructureTestBase;
import com.stockrescue.stores.application.OperationalConfiguration.TemperatureClass;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "stockrescue.inventory.messaging.topic=stockrescue.data-import-http.inventory.events.v1",
        "spring.kafka.consumer.group-id=stockrescue-data-import-http-test"
})
@ActiveProfiles("local")
@TestPropertySource(properties = {
        "stockrescue.data-import.upload.max-bytes=131072",
        "stockrescue.inventory.outbox-relay.enabled=false"
})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DataImportHttpTest extends InfrastructureTestBase {
    private static final int TEST_UPLOAD_LIMIT = 128 * 1024;
    private static final String PASSWORD = "data-import-http-test-passphrase";
    private static final byte[] VALID_CSV = "sku,name\r\nMILK-1,\"Fresh, milk\"\r\n".getBytes(StandardCharsets.UTF_8);
    private static final String PRODUCT_HEADERS = "sku,name,base_unit,date_marking_type,storage_category,category,classification_profile,classification_source_type,classification_evidence_reference,classification_reason";

    @LocalServerPort private int port;
    @Autowired private JdbcClient jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private PasswordEncoder encoder;
    @Autowired private FoodSafetyProductClassificationConfirmationService classifications;
    @Autowired private DataImportOutboxRepository dataImportOutbox;
    @Autowired private DataImportEventProcessor dataImportEvents;
    @Autowired private DataImportEventCodec dataImportEventCodec;
    @Autowired private InventoryOutboxRelay outboxRelay;
    @Autowired private InventoryMessagingMetrics messagingMetrics;
    @MockitoSpyBean private KafkaTemplate kafka;
    @MockitoSpyBean private ProductService products;

    private String passwordHash;
    private User admin;
    private User analyst;
    private User operator;
    private User otherAdmin;
    private UUID organization;
    private UUID otherOrganization;
    private UUID store;
    private UUID otherStore;

    @BeforeAll
    void hashPassword() { passwordHash = encoder.encode(PASSWORD); }

    @BeforeEach
    void createOrganizations() {
        admin = account();
        analyst = account();
        operator = account();
        otherAdmin = account();
        organization = organization(admin.id, "Data import test");
        otherOrganization = organization(otherAdmin.id, "Other data import test");
        store = store(organization, "IMPORT-A");
        otherStore = store(organization, "IMPORT-B");
        membership(organization, admin.id, "ORG_ADMIN");
        membership(organization, analyst.id, "MEMBER");
        UUID operatorMembership = membership(organization, operator.id, "MEMBER");
        jdbc.sql("INSERT INTO stockrescue.store_grant(id,org_id,membership_id,store_id,role) VALUES (:id,:org,:membership,:store,'INVENTORY_OPERATOR')")
                .param("id", UUID.randomUUID()).param("org", organization).param("membership", operatorMembership)
                .param("store", store).update();
        membership(otherOrganization, otherAdmin.id, "ORG_ADMIN");
    }

    @Test
    void authenticatedUploadIsDurableIdempotentTenantScopedAndAtomic() throws Exception {
        var adminBrowser = admin.browser();
        var sourceId = registerSource(adminBrowser, organization);
        var requestId = UUID.randomUUID();
        var upload = adminBrowser.upload(organization, sourceId, requestId, VALID_CSV, true);
        assertThat(upload.statusCode()).as(upload.body()).isEqualTo(201);
        var runId = UUID.fromString(tree(upload).path("run").path("runId").asString());
        assertThat(tree(upload).path("run").path("status").asString()).isEqualTo("SCANNED");
        assertThat(tree(upload).path("run").path("sourceRecordCount").asInt()).isEqualTo(1);

        var fileContent = jdbc.sql("SELECT content FROM stockrescue.data_import_file WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", runId)
                .query((row, index) -> row.getBytes("content")).single();
        assertThat(fileContent).containsExactly(VALID_CSV);
        var inspected = adminBrowser.get(runPath(organization, runId));
        assertThat(inspected.statusCode()).isEqualTo(200);
        assertThat(tree(inspected).path("rows").get(0).path("values").path("name").asString()).isEqualTo("Fresh, milk");

        var replay = adminBrowser.upload(organization, sourceId, requestId, VALID_CSV, true);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(tree(replay).path("idempotentReplay").asBoolean()).isTrue();
        assertThat(tree(replay).path("run").path("runId").asString()).isEqualTo(runId.toString());

        var changedReplay = adminBrowser.upload(organization, sourceId, requestId,
                "sku,name\nMILK-2,Other\n".getBytes(StandardCharsets.UTF_8), true);
        assertProblem(changedReplay, 409, "IMPORT_CONFLICT");

        var invalid = adminBrowser.upload(organization, sourceId, UUID.randomUUID(),
                "sku,name\nMILK-2\n".getBytes(StandardCharsets.UTF_8), true);
        assertProblem(invalid, 422, "IMPORT_INVALID_CSV");
        assertThat(count("data_import_run", organization)).isEqualTo(1);
        assertThat(count("data_import_file", organization)).isEqualTo(1);
        assertThat(count("data_import_staging_row", organization)).isEqualTo(1);
        assertThat(count("product", organization)).isZero();

        assertProblem(otherAdmin.browser().get(runPath(organization, runId)), 404, "RESOURCE_NOT_FOUND");
        var sameBytesInOtherTenant = registerSource(otherAdmin.browser(), otherOrganization);
        var independentUpload = otherAdmin.browser().upload(otherOrganization, sameBytesInOtherTenant,
                UUID.randomUUID(), VALID_CSV, true);
        assertThat(independentUpload.statusCode()).as(independentUpload.body()).isEqualTo(201);
    }

    @Test
    void importRunListUsesBoundedFiltersAndCurrentStoreReadAccess() throws Exception {
        var owner = admin.browser();
        UUID organizationSource = registerSource(owner, organization);
        UUID storeSource = registerSource(owner, organization, store, "run-list-store-source");
        var productUpload = owner.uploadDataset(organization, organizationSource, "PRODUCTS", null,
                UUID.randomUUID(), ("sku,name\r\nLIST-PRODUCT,Product for run list\r\n").getBytes(StandardCharsets.UTF_8));
        var salesUpload = owner.uploadDataset(organization, storeSource, "DAILY_SALES", store,
                UUID.randomUUID(), ("store,sku,local_date,sold_quantity,source_reference\r\n"
                        + "IMPORT-A,LIST-PRODUCT,2026-03-28,2,daily-run-list\r\n").getBytes(StandardCharsets.UTF_8));
        assertThat(productUpload.statusCode()).as(productUpload.body()).isEqualTo(201);
        assertThat(salesUpload.statusCode()).as(salesUpload.body()).isEqualTo(201);
        UUID productRun = UUID.fromString(tree(productUpload).path("run").path("runId").asString());
        UUID salesRun = UUID.fromString(tree(salesUpload).path("run").path("runId").asString());
        String listPath = "/api/v1/organizations/" + organization + "/data-imports/runs";

        var firstPage = owner.get(listPath + "?offset=0&limit=1");
        assertThat(firstPage.statusCode()).as(firstPage.body()).isEqualTo(200);
        assertThat(tree(firstPage).path("items").size()).isEqualTo(1);
        assertThat(tree(firstPage).path("hasMore").asBoolean()).isTrue();
        var secondPage = owner.get(listPath + "?offset=1&limit=1");
        assertThat(secondPage.statusCode()).as(secondPage.body()).isEqualTo(200);
        assertThat(tree(secondPage).path("items").size()).isEqualTo(1);
        assertThat(tree(secondPage).path("hasMore").asBoolean()).isFalse();
        var pageRunIds = new java.util.ArrayList<String>();
        pageRunIds.addAll(runIds(tree(firstPage)));
        pageRunIds.addAll(runIds(tree(secondPage)));
        assertThat(pageRunIds).containsExactlyInAnyOrder(productRun.toString(), salesRun.toString());

        var filtered = owner.get(listPath + "?dataset=DAILY_SALES&sourceId=" + storeSource + "&storeId=" + store);
        assertThat(filtered.statusCode()).as(filtered.body()).isEqualTo(200);
        assertThat(runIds(tree(filtered))).containsExactly(salesRun.toString());
        var operatorRuns = operator.browser().get(listPath);
        assertThat(operatorRuns.statusCode()).as(operatorRuns.body()).isEqualTo(200);
        assertThat(runIds(tree(operatorRuns))).containsExactly(salesRun.toString());
        var operatorCatalogRuns = operator.browser().get(listPath + "?dataset=PRODUCTS");
        assertThat(operatorCatalogRuns.statusCode()).as(operatorCatalogRuns.body()).isEqualTo(200);
        assertThat(tree(operatorCatalogRuns).path("items")).isEmpty();
        var unassignedStoreRuns = operator.browser().get(listPath + "?storeId=" + otherStore);
        assertThat(unassignedStoreRuns.statusCode()).as(unassignedStoreRuns.body()).isEqualTo(200);
        assertThat(tree(unassignedStoreRuns).path("items")).isEmpty();
        var analystRuns = analyst.browser().get(listPath);
        assertThat(analystRuns.statusCode()).as(analystRuns.body()).isEqualTo(200);
        assertThat(tree(analystRuns).path("items")).isEmpty();
        var foreignRuns = otherAdmin.browser().get(listPath);
        assertProblem(foreignRuns, 404, "RESOURCE_NOT_FOUND");
    }

    @Test
    void mappingValidationAndExactPreviewAreDurableAndNeverWriteCanonicalBusinessData() throws Exception {
        var browser = admin.browser();
        var sourceId = registerSource(browser, organization);
        var csv = (PRODUCT_HEADERS + "\r\nMILK-1,Milk,EA,BEST_BEFORE,CHILLED,DAIRY,REFRIGERATION_REQUIRED,SUPPLIER_DOCUMENT,supplier-sheet-1,Reviewed package evidence\r\n")
                .getBytes(StandardCharsets.UTF_8);
        var uploaded = browser.upload(organization, sourceId, UUID.randomUUID(), csv, true);
        assertThat(uploaded.statusCode()).as(uploaded.body()).isEqualTo(201);
        UUID runId = UUID.fromString(tree(uploaded).path("run").path("runId").asString());
        var before = Map.of("store", count("store", organization), "product", count("product", organization),
                "lot", count("manufacturer_lot", organization), "position", count("stock_position", organization),
                "movement", count("stock_movement", organization), "receipt", count("goods_receipt", organization));

        var template = browser.get("/api/v1/organizations/" + organization + "/data-imports/templates/PRODUCTS");
        assertThat(template.statusCode()).isEqualTo(200);
        assertThat(tree(template).path("csvHeader").asString()).isEqualTo(PRODUCT_HEADERS + ",gtin");
        assertThat(tree(template).path("maximumUploadBytes").asInt()).isEqualTo(TEST_UPLOAD_LIMIT);
        assertThat(tree(template).path("maximumRecordCount").asInt()).isEqualTo(100000);
        assertThat(tree(template).path("maximumColumnCount").asInt()).isEqualTo(100);
        assertThat(tree(template).path("fields").get(0).path("kind").asString()).isEqualTo("SKU");
        var openingTemplate = browser.get("/api/v1/organizations/" + organization + "/data-imports/templates/OPENING_STOCK");
        assertThat(tree(openingTemplate).path("fields").get(4).path("kind").asString()).isEqualTo("QUANTITY_EA");
        assertThat(tree(openingTemplate).path("fields").get(5).path("kind").asString()).isEqualTo("DATE");

        var columns = java.util.Arrays.stream(PRODUCT_HEADERS.split(","))
                .map(header -> Map.of("sourceColumn", header, "targetField", header, "ignored", false)).toList();
        var saved = browser.writeJson("POST", runPath(organization, runId) + "/mapping", Map.of(
                "columns", columns, "dateFormat", "NONE", "quantityFormat", "NONE"));
        assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);
        assertThat(tree(saved).path("mappingRevision").asInt()).isEqualTo(1);
        var resumedMapping = browser.get(runPath(organization, runId) + "/mapping");
        assertThat(resumedMapping.statusCode()).as(resumedMapping.body()).isEqualTo(200);
        assertThat(tree(resumedMapping).path("mappingRevision").asInt()).isEqualTo(1);
        assertThat(tree(resumedMapping).path("mapping").path("fields").path("sku").asString()).isEqualTo("sku");
        assertThat(tree(resumedMapping).path("mappingSha256").asString()).hasSize(64);

        var validated = browser.writeJson("POST", runPath(organization, runId) + "/validation", Map.of());
        assertThat(validated.statusCode()).as(validated.body()).isEqualTo(200);
        assertThat(tree(validated).path("blockingCount").asInt()).isZero();
        assertThat(tree(validated).path("warningCount").asInt()).isEqualTo(1);
        assertThat(tree(validated).path("canCreatePreview").asBoolean()).isTrue();
        var issuePath = runPath(organization, runId) + "/issues?validationRevision=1&limit=10";
        var issues = browser.get(issuePath);
        assertThat(issues.statusCode()).isEqualTo(200);
        assertThat(tree(issues).path("items").get(0).path("code").asString()).isEqualTo("PRODUCT_OPERATOR_CONFIRMATION_REQUIRED");
        var filteredIssues = browser.get(issuePath + "&code=PRODUCT_OPERATOR_CONFIRMATION_REQUIRED&severity=WARNING&recordNumber=1&fieldKey=classification_profile");
        assertThat(filteredIssues.statusCode()).as(filteredIssues.body()).isEqualTo(200);
        assertThat(tree(filteredIssues).path("items")).hasSize(1);
        assertThat(tree(filteredIssues).path("items").get(0).path("fieldKey").asString()).isEqualTo("classification_profile");
        var unmatchedIssues = browser.get(issuePath + "&code=PRODUCT_OPERATOR_CONFIRMATION_REQUIRED&severity=ERROR");
        assertThat(tree(unmatchedIssues).path("items")).isEmpty();
        var report = browser.get(runPath(organization, runId) + "/issues.csv?validationRevision=1&limit=10");
        assertThat(report.statusCode()).isEqualTo(200);
        assertThat(report.headers().firstValue("content-type").orElse("")).startsWith("text/csv");
        assertThat(report.headers().firstValue("content-disposition").orElse("")).contains("attachment")
                .contains("data-import-issues.csv");
        assertThat(report.body()).contains("PRODUCT_OPERATOR_CONFIRMATION_REQUIRED").doesNotContain(organization.toString());

        var previewResponse = browser.writeJson("POST", runPath(organization, runId) + "/preview", Map.of());
        assertThat(previewResponse.statusCode()).as(previewResponse.body()).isEqualTo(201);
        var preview = tree(previewResponse);
        assertThat(preview.path("recordCount").asInt()).isEqualTo(1);
        assertThat(preview.path("warningCount").asInt()).isEqualTo(1);
        String fingerprint = preview.path("previewSha256").asString();
        var previewPage = browser.get(runPath(organization, runId) + "/preview?mappingRevision=1&validationRevision=1&limit=10");
        assertThat(previewPage.statusCode()).isEqualTo(200);
        assertThat(tree(previewPage).path("previewSha256").asString()).isEqualTo(fingerprint);
        assertThat(tree(previewPage).path("items").get(0).path("canonicalValues").path("sku").asString()).isEqualTo("MILK-1");
        assertThat(tree(previewPage).path("items").get(0).path("plannedAction").asString()).isEqualTo("CREATE");

        var stale = browser.writeJson("POST", runPath(organization, runId) + "/preview/confirm",
                Map.of("previewSha256", "00".repeat(32), "acknowledgeWarnings", true));
        assertProblem(stale, 409, "IMPORT_CONFLICT");
        var unacknowledged = browser.writeJson("POST", runPath(organization, runId) + "/preview/confirm",
                Map.of("previewSha256", fingerprint, "acknowledgeWarnings", false));
        assertProblem(unacknowledged, 400, "INVALID_REQUEST");
        var confirmed = browser.writeJson("POST", runPath(organization, runId) + "/preview/confirm",
                Map.of("previewSha256", fingerprint, "acknowledgeWarnings", true));
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        assertThat(tree(confirmed).path("status").asString()).isEqualTo("READY_TO_COMMIT");
        var replay = browser.writeJson("POST", runPath(organization, runId) + "/preview/confirm",
                Map.of("previewSha256", fingerprint, "acknowledgeWarnings", true));
        assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
        assertThat(tree(replay).path("idempotentReplay").asBoolean()).isTrue();

        assertThat(count("data_import_preview_manifest", organization)).isEqualTo(1);
        assertThat(count("data_import_preview_row", organization)).isEqualTo(1);
        assertThat(jdbc.sql("SELECT preview_bytes FROM stockrescue.data_import_storage_usage WHERE org_id=:org")
                .param("org", organization).query(Long.class).single()).isPositive();
        assertThat(Map.of("store", count("store", organization), "product", count("product", organization),
                "lot", count("manufacturer_lot", organization), "position", count("stock_position", organization),
                "movement", count("stock_movement", organization), "receipt", count("goods_receipt", organization)))
                .isEqualTo(before);

        var remappedColumns = java.util.Arrays.stream(PRODUCT_HEADERS.split(","))
                .map(header -> Map.of("sourceColumn", header,
                        "targetField", "sku".equals(header) ? "name" : "name".equals(header) ? "sku" : header,
                        "ignored", false)).toList();
        var remapped = browser.writeJson("POST", runPath(organization, runId) + "/mapping", Map.of(
                "columns", remappedColumns, "dateFormat", "NONE", "quantityFormat", "NONE"));
        assertThat(remapped.statusCode()).as(remapped.body()).isEqualTo(200);
        assertThat(tree(remapped).path("mappingRevision").asInt()).isEqualTo(2);
        assertProblem(browser.get(issuePath), 409, "IMPORT_CONFLICT");
        assertProblem(browser.get(runPath(organization, runId) + "/issues.csv?validationRevision=1&limit=10"),
                409, "IMPORT_CONFLICT");
        var staleConfirmation = browser.writeJson("POST", runPath(organization, runId) + "/preview/confirm",
                Map.of("previewSha256", fingerprint, "acknowledgeWarnings", true));
        assertProblem(staleConfirmation, 409, "IMPORT_CONFLICT");
        var revalidated = browser.writeJson("POST", runPath(organization, runId) + "/validation", Map.of());
        assertThat(revalidated.statusCode()).as(revalidated.body()).isEqualTo(200);
        assertThat(tree(revalidated).path("validationRevision").asInt()).isEqualTo(2);
        var currentIssues = browser.get(runPath(organization, runId) + "/issues?validationRevision=2&limit=10");
        assertThat(currentIssues.statusCode()).isEqualTo(200);
        assertThat(tree(currentIssues).path("warningCount").asInt()).isEqualTo(1);
    }

    @Test
    void importRunCanBeSafelyAbortedAndExactAbortReplayReturnsTheDurableOutcome() throws Exception {
        var browser = admin.browser();
        var sourceId = registerSource(browser, organization);
        var upload = browser.upload(organization, sourceId, UUID.randomUUID(), VALID_CSV, true);
        assertThat(upload.statusCode()).as(upload.body()).isEqualTo(201);
        UUID runId = UUID.fromString(tree(upload).path("run").path("runId").asString());

        var aborted = browser.writeJson("POST", runPath(organization, runId) + "/abort", Map.of());
        assertThat(aborted.statusCode()).as(aborted.body()).isEqualTo(200);
        assertThat(tree(aborted).path("status").asString()).isEqualTo("ABORTED");
        assertThat(tree(aborted).path("idempotentReplay").asBoolean()).isFalse();

        var replay = browser.writeJson("POST", runPath(organization, runId) + "/abort", Map.of());
        assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
        assertThat(tree(replay).path("status").asString()).isEqualTo("ABORTED");
        assertThat(tree(replay).path("version").asLong()).isEqualTo(tree(aborted).path("version").asLong());
        assertThat(tree(replay).path("idempotentReplay").asBoolean()).isTrue();

        var resumed = browser.get(runPath(organization, runId));
        assertThat(tree(resumed).path("status").asString()).isEqualTo("ABORTED");
        assertProblem(browser.writeJson("POST", runPath(organization, runId) + "/activate", Map.of()),
                409, "IMPORT_CONFLICT");
    }

    @Test
    void repeatedLogicalIdentitiesBlockPreviewAndMarkEachSourceRowOnce() throws Exception {
        var browser = admin.browser();
        var sourceId = registerSource(browser, organization);
        var row = "MILK-1,Milk,EA,BEST_BEFORE,CHILLED,DAIRY,REFRIGERATION_REQUIRED,SUPPLIER_DOCUMENT,supplier-sheet-1,Reviewed evidence";
        var csv = (PRODUCT_HEADERS + "\r\n" + row + "\r\n" + row + "\r\n" + row + "\r\n")
                .getBytes(StandardCharsets.UTF_8);
        var uploaded = browser.upload(organization, sourceId, UUID.randomUUID(), csv, true);
        assertThat(uploaded.statusCode()).as(uploaded.body()).isEqualTo(201);
        UUID runId = UUID.fromString(tree(uploaded).path("run").path("runId").asString());
        var columns = java.util.Arrays.stream(PRODUCT_HEADERS.split(","))
                .map(header -> Map.of("sourceColumn", header, "targetField", header, "ignored", false)).toList();
        var saved = browser.writeJson("POST", runPath(organization, runId) + "/mapping", Map.of(
                "columns", columns, "dateFormat", "NONE", "quantityFormat", "NONE"));
        assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);
        var validated = browser.writeJson("POST", runPath(organization, runId) + "/validation", Map.of());
        assertThat(validated.statusCode()).as(validated.body()).isEqualTo(200);
        assertThat(tree(validated).path("blockingCount").asInt()).isEqualTo(3);
        assertThat(tree(validated).path("canCreatePreview").asBoolean()).isFalse();

        var issues = browser.get(runPath(organization, runId) + "/issues?validationRevision=1&limit=10");
        assertThat(issues.statusCode()).isEqualTo(200);
        var duplicateRows = new java.util.ArrayList<Integer>();
        for (var issue : tree(issues).path("items")) {
            if ("DUPLICATE_LOGICAL_ROW".equals(issue.path("code").asString())) {
                duplicateRows.add(issue.path("recordNumber").asInt());
            }
        }
        assertThat(duplicateRows).containsExactlyInAnyOrder(1, 2, 3);
        var preview = browser.writeJson("POST", runPath(organization, runId) + "/preview", Map.of());
        assertProblem(preview, 409, "IMPORT_CONFLICT");
        assertThat(count("product", organization)).isZero();
    }

    @Test
    void normalizedPreviewFingerprintIgnoresRowOrderFilenameAndHarmlessFormatting() throws Exception {
        var browser = admin.browser();
        var sourceId = registerSource(browser, organization);
        String milk = "milk-1, Milk ,EA,BEST_BEFORE,CHILLED,DAIRY,REFRIGERATION_REQUIRED,SUPPLIER_DOCUMENT,supplier-sheet-1,Reviewed evidence";
        String bread = "bread-1,Bread,EA,BEST_BEFORE,CHILLED,DAIRY,REFRIGERATION_REQUIRED,SUPPLIER_DOCUMENT,supplier-sheet-2,Reviewed evidence";
        var first = previewProductCsv(browser, sourceId,
                (PRODUCT_HEADERS + "\r\n" + milk + "\r\n" + bread + "\r\n").getBytes(StandardCharsets.UTF_8),
                "first-products.csv");
        var second = previewProductCsv(browser, sourceId,
                (PRODUCT_HEADERS + "\r\n" + bread.replace("bread-1", "BREAD-1") + "\r\n"
                        + milk.replace("milk-1", "MILK-1") + "\r\n").getBytes(StandardCharsets.UTF_8),
                "reordered-products.csv");

        assertThat(second.path("normalizedSha256").asString()).isEqualTo(first.path("normalizedSha256").asString());
        assertThat(second.path("previewSha256").asString()).isNotEqualTo(first.path("previewSha256").asString());
        assertThat(count("product", organization)).isZero();
    }

    @Test
    void confirmedProductImportActivatesOnceWithCanonicalIdentityProvenanceAuditAndOutbox() throws Exception {
        var browser = admin.browser();
        var sourceId = registerSource(browser, organization);
        String productRow = "MILK-1,Milk,EA,BEST_BEFORE,CHILLED,DAIRY,REFRIGERATION_REQUIRED,SUPPLIER_DOCUMENT,package-label-1,Reviewed package evidence";
        var prepared = prepareRun(browser, organization, sourceId, null, "PRODUCTS", PRODUCT_HEADERS, productRow);

        var activationPath = runPath(organization, prepared.runId()) + "/activate";
        var activated = browser.writeJson("POST", activationPath, Map.of());
        assertThat(activated.statusCode()).as(activated.body()).isEqualTo(201);
        assertThat(tree(activated).path("status").asString()).isEqualTo("COMMITTED");
        assertThat(tree(activated).path("idempotentReplay").asBoolean()).isFalse();
        assertThat(tree(activated).path("outcome").path("createdCount").asInt()).isEqualTo(1);
        var activationOutcome = tree(activated).path("outcome");
        UUID manifestId = UUID.fromString(activationOutcome.path("manifestId").asString());
        UUID auditEntryId = UUID.fromString(activationOutcome.path("auditEntryId").asString());
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_preview_manifest WHERE org_id=:org AND id=:id")
                .param("org", organization).param("id", manifestId).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org AND id=:id")
                .param("org", organization).param("id", auditEntryId).query(Long.class).single()).isEqualTo(1);

        UUID productId = jdbc.sql("SELECT id FROM stockrescue.product WHERE org_id=:org AND sku_normalized='MILK-1'")
                .param("org", organization).query(UUID.class).single();
        assertThat(count("product", organization)).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.food_safety_product_classification_confirmation WHERE org_id=:org AND product_id=:product")
                .param("org", organization).param("product", productId).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("""
                SELECT count(*) FROM stockrescue.data_import_source_identity i
                JOIN stockrescue.data_import_identity_binding b ON b.org_id=i.org_id AND b.source_identity_id=i.id
                JOIN stockrescue.data_import_provenance p ON p.org_id=i.org_id AND p.source_identity_id=i.id
                WHERE i.org_id=:org AND i.source_id=:source AND i.dataset_type='PRODUCTS'
                    AND i.external_id='MILK-1' AND b.entity_type='PRODUCT' AND b.product_id=:product
                    AND p.run_id=:run AND p.revision=1
                """).param("org", organization).param("source", sourceId).param("product", productId)
                .param("run", prepared.runId()).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_activation_outcome WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", prepared.runId()).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_outbox_event WHERE org_id=:org AND run_id=:run AND event_type='ImportActivated'")
                .param("org", organization).param("run", prepared.runId()).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org AND resource_type='data-import-activation' AND resource_id=:run AND action='IMPORT_ACTIVATED'")
                .param("org", organization).param("run", prepared.runId()).query(Long.class).single()).isEqualTo(1);
        assertThat(count("stock_position", organization)).isZero();
        assertThat(count("stock_movement", organization)).isZero();
        assertThat(count("goods_receipt", organization)).isZero();

        var replay = browser.writeJson("POST", activationPath, Map.of());
        assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
        assertThat(tree(replay).path("idempotentReplay").asBoolean()).isTrue();
        assertThat(UUID.fromString(tree(replay).path("outcome").path("manifestId").asString())).isEqualTo(manifestId);
        assertThat(UUID.fromString(tree(replay).path("outcome").path("auditEntryId").asString())).isEqualTo(auditEntryId);
        assertThat(count("product", organization)).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_provenance p JOIN stockrescue.data_import_source_identity i ON i.org_id=p.org_id AND i.id=p.source_identity_id WHERE i.org_id=:org AND i.source_id=:source AND p.run_id=:run")
                .param("org", organization).param("source", sourceId).param("run", prepared.runId()).query(Long.class).single()).isEqualTo(1);

        var equivalentRun = prepareRun(browser, organization, sourceId, null, "PRODUCTS", PRODUCT_HEADERS, productRow);
        var equivalentActivation = browser.writeJson("POST", runPath(organization, equivalentRun.runId()) + "/activate", Map.of());
        assertThat(equivalentActivation.statusCode()).as(equivalentActivation.body()).isEqualTo(201);
        assertThat(tree(equivalentActivation).path("outcome").path("createdCount").asInt()).isZero();
        assertThat(tree(equivalentActivation).path("outcome").path("reusedCount").asInt()).isEqualTo(1);
        assertThat(jdbc.sql("""
                SELECT p.revision FROM stockrescue.data_import_provenance p
                JOIN stockrescue.data_import_source_identity i ON i.org_id=p.org_id AND i.id=p.source_identity_id
                WHERE i.org_id=:org AND i.source_id=:source AND i.external_id='MILK-1' ORDER BY p.revision
                """).param("org", organization).param("source", sourceId).query(Integer.class).list()).containsExactly(1, 2);

        var changedIdentity = stageRun(browser, organization, sourceId, null, "PRODUCTS", PRODUCT_HEADERS,
                "MILK-1,Different milk,EA,BEST_BEFORE,CHILLED,DAIRY,REFRIGERATION_REQUIRED,SUPPLIER_DOCUMENT,package-label-1,Reviewed package evidence");
        var changedIdentityValidation = browser.writeJson("POST", runPath(organization, changedIdentity.runId()) + "/validation", Map.of());
        assertThat(tree(changedIdentityValidation).path("blockingCount").asInt()).isPositive();
        assertThat(browser.get(runPath(organization, changedIdentity.runId()) + "/issues?validationRevision=1&limit=10").body())
                .contains("PRODUCT_IDENTITY_CONFLICT");
        assertThat(count("product", organization)).isEqualTo(1);
    }

    @Test
    void productImportAcceptsAnUnmatchedValidGtinAndBlocksAnExistingMatchForOperatorReview() throws Exception {
        var browser = admin.browser();
        var sourceId = registerSource(browser, organization);
        String headers = PRODUCT_HEADERS + ",gtin";
        String row = "GTIN-MILK,Milk with barcode,EA,BEST_BEFORE,CHILLED,DAIRY,REFRIGERATION_REQUIRED,SUPPLIER_DOCUMENT,package-label-gtin,Reviewed package evidence,4006381333931";
        var prepared = prepareRun(browser, organization, sourceId, null, "PRODUCTS", headers, row);
        var activated = browser.writeJson("POST", runPath(organization, prepared.runId()) + "/activate", Map.of());
        assertThat(activated.statusCode()).as(activated.body()).isEqualTo(201);
        assertThat(jdbc.sql("SELECT gtin FROM stockrescue.product WHERE org_id=:org AND sku_normalized='GTIN-MILK'")
                .param("org", organization).query(String.class).single()).isEqualTo("4006381333931");

        var duplicate = stageRun(browser, organization, sourceId, null, "PRODUCTS", headers,
                "GTIN-MILK-2,Other milk with same barcode,EA,BEST_BEFORE,CHILLED,DAIRY,REFRIGERATION_REQUIRED,SUPPLIER_DOCUMENT,package-label-gtin-2,Reviewed package evidence,4006381333931");
        var validation = browser.writeJson("POST", runPath(organization, duplicate.runId()) + "/validation", Map.of());
        assertThat(validation.statusCode()).as(validation.body()).isEqualTo(200);
        assertThat(tree(validation).path("blockingCount").asInt()).isPositive();
        assertThat(browser.get(runPath(organization, duplicate.runId()) + "/issues?validationRevision=1&limit=10").body())
                .contains("GTIN_REVIEW_REQUIRED");
        assertThat(count("product", organization)).isEqualTo(1);
    }

    @Test
    void revokedOrganizationRoleBlocksAReviewedCatalogActivation() throws Exception {
        var browser = admin.browser();
        var sourceId = registerSource(browser, organization);
        var prepared = prepareRun(browser, organization, sourceId, null, "PRODUCTS", PRODUCT_HEADERS,
                "REVOKED-1,Revoked import,EA,BEST_BEFORE,CHILLED,DAIRY,REFRIGERATION_REQUIRED,SUPPLIER_DOCUMENT,evidence-1,Reviewed evidence");

        membership(organization, otherAdmin.id, "ORG_ADMIN");
        var roleChange = otherAdmin.browser().writeJson("PATCH",
                "/api/v1/organizations/" + organization + "/members/" + membershipId(organization, admin.id) + "/role",
                Map.of("role", "MEMBER", "version", 0, "reason", "Revoke catalog administration"));
        assertThat(roleChange.statusCode()).as(roleChange.body()).isEqualTo(200);

        assertProblem(browser.writeJson("POST", runPath(organization, prepared.runId()) + "/activate", Map.of()),
                403, "ACCESS_DENIED");
        assertThat(count("product", organization)).isZero();
        assertThat(jdbc.sql("SELECT status FROM stockrescue.data_import_run WHERE org_id=:org AND id=:run")
                .param("org", organization).param("run", prepared.runId()).query(String.class).single()).isEqualTo("READY_TO_COMMIT");
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_activation_outcome WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", prepared.runId()).query(Long.class).single()).isZero();
    }

    @Test
    void productArchivedAfterPreviewCannotBeReusedByActivation() throws Exception {
        var browser = admin.browser();
        var sourceId = registerSource(browser, organization);
        String row = "ARCHIVE-1,Archived product,EA,BEST_BEFORE,CHILLED,DAIRY,REFRIGERATION_REQUIRED,SUPPLIER_DOCUMENT,evidence-1,Reviewed evidence";
        var first = prepareRun(browser, organization, sourceId, null, "PRODUCTS", PRODUCT_HEADERS, row);
        assertThat(browser.writeJson("POST", runPath(organization, first.runId()) + "/activate", Map.of()).statusCode())
                .isEqualTo(201);
        UUID productId = jdbc.sql("SELECT id FROM stockrescue.product WHERE org_id=:org AND sku_normalized='ARCHIVE-1'")
                .param("org", organization).query(UUID.class).single();
        long productVersion = jdbc.sql("SELECT version FROM stockrescue.product WHERE org_id=:org AND id=:product")
                .param("org", organization).param("product", productId).query(Long.class).single();
        var reviewedReuse = prepareRun(browser, organization, sourceId, null, "PRODUCTS", PRODUCT_HEADERS, row);

        MDC.put("correlationId", UUID.randomUUID().toString());
        try {
            products.archive(admin.id, organization, productId, UUID.randomUUID(), productVersion,
                    "Archive before import activation");
        } finally {
            MDC.remove("correlationId");
        }

        assertProblem(browser.writeJson("POST", runPath(organization, reviewedReuse.runId()) + "/activate", Map.of()),
                409, "IMPORT_CONFLICT");
        assertThat(jdbc.sql("SELECT active FROM stockrescue.product WHERE org_id=:org AND id=:product")
                .param("org", organization).param("product", productId).query(Boolean.class).single()).isFalse();
        assertThat(jdbc.sql("SELECT status FROM stockrescue.data_import_run WHERE org_id=:org AND id=:run")
                .param("org", organization).param("run", reviewedReuse.runId()).query(String.class).single()).isEqualTo("READY_TO_COMMIT");
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_provenance WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", reviewedReuse.runId()).query(Long.class).single()).isZero();
    }

    @Test
    void importOnboardingCreatesNoPhysicalStorageAndLeavesManualStoresUnchanged() throws Exception {
        var browser = admin.browser();
        var sourceId = registerSource(browser, organization);
        var prepared = prepareRun(browser, organization, sourceId, null, "STORES",
                "external_store_id,code,name,timezone,address_line1,city,postal_code,country_code",
                "upstream-store-01,NEW-IMPORT,New imported store,UTC,,,,", "IMPORT_ONBOARDING");

        var activated = browser.writeJson("POST", runPath(organization, prepared.runId()) + "/activate", Map.of());
        assertThat(activated.statusCode()).as(activated.body()).isEqualTo(201);
        UUID importedStore = jdbc.sql("SELECT id FROM stockrescue.store WHERE org_id=:org AND code_normalized='NEW-IMPORT'")
                .param("org", organization).query(UUID.class).single();
        var importedDetails = browser.get("/api/v1/organizations/" + organization + "/stores/" + importedStore);
        assertThat(importedDetails.statusCode()).isEqualTo(200);
        assertThat(tree(importedDetails).path("importOnboarding").asBoolean()).isTrue();
        assertThat(tree(importedDetails).path("physicalConfigurationRequired").asBoolean()).isTrue();
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.storage_location WHERE org_id=:org AND store_id=:store")
                .param("org", organization).param("store", importedStore).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT import_onboarding FROM stockrescue.store WHERE org_id=:org AND id=:store")
                .param("org", organization).param("store", store).query(Boolean.class).single()).isFalse();
        var manualDetails = browser.get("/api/v1/organizations/" + organization + "/stores/" + store);
        assertThat(tree(manualDetails).path("importOnboarding").asBoolean()).isFalse();
    }

    @Test
    void approvedOpeningCutoverPostsOncePreservesHistoricalSalesAndEnablesOrdinaryOperations() throws Exception {
        var owner = admin.browser();
        var approver = otherAdmin.browser();
        membership(organization, otherAdmin.id, "ORG_ADMIN");
        var sourceId = registerSource(owner, organization);
        var importedStoreRun = prepareRun(owner, organization, sourceId, null, "STORES",
                "external_store_id,code,name,timezone,address_line1,city,postal_code,country_code",
                "cutover-store-01,CUTOVER-STORE,Cutover store,Europe/Warsaw,,,,", "IMPORT_ONBOARDING");
        var importedStore = owner.writeJson("POST", runPath(organization, importedStoreRun.runId()) + "/activate", Map.of());
        assertThat(importedStore.statusCode()).as(importedStore.body()).isEqualTo(201);
        UUID cutoverStore = jdbc.sql("SELECT id FROM stockrescue.store WHERE org_id=:org AND code_normalized='CUTOVER-STORE'")
                .param("org", organization).query(UUID.class).single();
        UUID storeActivationEvent=jdbc.sql("SELECT id FROM stockrescue.data_import_outbox_event WHERE org_id=:org AND run_id=:run")
                .param("org",organization).param("run",importedStoreRun.runId()).query(UUID.class).single();
        double handledBeforeBrokerRecovery=messagingMetrics.dataImportHandledCount();
        var brokerAttempts=new AtomicInteger();
        doAnswer(invocation->{
            ProducerRecord<String,String> record=invocation.getArgument(0);
            if(record.value().contains(storeActivationEvent.toString())) {
                int attempt=brokerAttempts.getAndIncrement();
                if(attempt==0) return java.util.concurrent.CompletableFuture.failedFuture(
                        new KafkaException("simulated broker outage"));
                if(attempt==1) {
                    ((java.util.concurrent.CompletableFuture<?>)invocation.callRealMethod()).get(10,TimeUnit.SECONDS);
                    return java.util.concurrent.CompletableFuture.failedFuture(
                            new java.util.concurrent.TimeoutException("broker acknowledgement was uncertain"));
                }
            }
            return invocation.callRealMethod();
        }).when(kafka).send(org.mockito.ArgumentMatchers.<ProducerRecord<String,String>>any());
        outboxRelay.dispatchOnce();
        var outageStatus=dataImportOutbox.status(organization,importedStoreRun.runId());
        assertThat(outageStatus.state()).isEqualTo("RETRYING");
        assertThat(outageStatus.lastErrorCode()).isEqualTo("BROKER_UNAVAILABLE");
        var outageView=owner.get("/api/v1/organizations/"+organization+"/data-imports/runs/"
                +importedStoreRun.runId()+"/event-delivery");
        assertThat(tree(outageView).path("businessStatus").asString()).isEqualTo("COMMITTED");
        assertThat(tree(outageView).path("deliveryStatus").asString()).isEqualTo("RETRYING");
        await().atMost(Duration.ofSeconds(5)).untilAsserted(()->assertThat(jdbc.sql(
                "SELECT next_attempt_at<=clock_timestamp() FROM stockrescue.data_import_outbox_delivery WHERE event_id=:event")
                .param("event",storeActivationEvent).query(Boolean.class).single()).isTrue());
        outboxRelay.dispatchOnce();
        assertThat(dataImportOutbox.status(organization,importedStoreRun.runId()).state()).isEqualTo("RETRYING");
        assertThat(dataImportOutbox.status(organization,importedStoreRun.runId()).lastErrorCode()).isEqualTo("BROKER_UNAVAILABLE");
        await().atMost(Duration.ofSeconds(5)).untilAsserted(()->assertThat(jdbc.sql(
                "SELECT next_attempt_at<=clock_timestamp() FROM stockrescue.data_import_outbox_delivery WHERE event_id=:event")
                .param("event",storeActivationEvent).query(Boolean.class).single()).isTrue());
        outboxRelay.dispatchOnce();
        await().atMost(Duration.ofSeconds(20)).untilAsserted(()->{
            assertThat(dataImportOutbox.status(organization,importedStoreRun.runId()).state()).isEqualTo("PUBLISHED");
            assertThat(dataImportOutbox.status(organization,importedStoreRun.runId()).attemptCount()).isEqualTo(3);
            assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_event_inbox WHERE org_id=:org AND event_id=:event")
                    .param("org",organization).param("event",storeActivationEvent).query(Long.class).single()).isEqualTo(1);
            assertThat(messagingMetrics.dataImportHandledCount()).isGreaterThan(handledBeforeBrokerRecovery);
        });

        String storePath = "/api/v1/organizations/" + organization + "/stores/" + cutoverStore;
        var zoneResponse = owner.writeJson("POST", storePath + "/storage-zones",
                Map.of("name", "Ambient storage", "temperatureClass", "AMBIENT"));
        assertThat(zoneResponse.statusCode()).as(zoneResponse.body()).isEqualTo(201);
        UUID zone = UUID.fromString(tree(zoneResponse).path("id").asString());
        var locationsByCode = new java.util.HashMap<String, UUID>();
        for (String code : java.util.List.of("A-01", "A-02")) {
            var location = owner.writeJson("POST", storePath + "/storage-locations", Map.of(
                    "requestId", UUID.randomUUID(), "code", code, "name", "Shelf " + code, "zoneId", zone));
            assertThat(location.statusCode()).as(location.body()).isEqualTo(201);
            locationsByCode.put(code, UUID.fromString(tree(location).path("id").asString()));
        }
        UUID firstLocation = locationsByCode.get("A-01");

        var productResponse = owner.writeJson("POST", "/api/v1/organizations/" + organization + "/products", Map.of(
                "requestId", UUID.randomUUID(), "sku", "CUTOVER-BAKERY", "name", "Packaged bakery product",
                "baseUnit", "EA", "category", "BAKERY", "temperatureClass", "AMBIENT"));
        assertThat(productResponse.statusCode()).as(productResponse.body()).isEqualTo(201);
        UUID product = UUID.fromString(tree(productResponse).path("id").asString());
        var classification = owner.writeJson("POST", "/api/v1/organizations/" + organization + "/products/" + product
                + "/classification-evidence/operator-confirmations", Map.of(
                        "requestId", UUID.randomUUID(), "expectedProductVersion", 0, "category", "BAKERY",
                        "temperatureClass", "AMBIENT", "productProfile", "PACKAGED_SHELF_STABLE_DRY_BAKERY",
                        "sourceType", "ORIGINAL_PACKAGE", "evidenceReference", "package:cutover-product-label",
                        "reason", "Reviewed declared bakery category and storage label"));
        assertThat(classification.statusCode()).as(classification.body()).isEqualTo(201);
        var policy = owner.writeJson("POST", "/api/v1/organizations/" + organization
                + "/food-safety-profiles/BAKERY/AMBIENT/versions", Map.of(
                        "requestId", UUID.randomUUID(), "expectedVersion", 0, "reason", "Reviewed current bakery evidence",
                        "partialDateRule", "NO_NORMALIZATION", "reviewProvenance",
                        Map.of("source", "Reviewed food safety policy", "reference", "policy:cutover-review")));
        assertThat(policy.statusCode()).as(policy.body()).isEqualTo(201);

        var lotResponse = owner.writeJson("POST", "/api/v1/organizations/" + organization + "/lots", Map.of(
                "requestId", UUID.randomUUID(), "storeId", cutoverStore, "productId", product,
                "lotCode", "CUTOVER-LOT-01", "identityState", "CONFIRMED",
                "manufacturerIdentityKey", "registry:cutover-maker", "manufacturerVerified", true,
                "manufacturerProvenance", Map.of("source", "Manufacturer registry", "reference", "registry:cutover-maker"),
                "dateMarking", Map.of("labeledValue", "2027-12-31", "type", "BEST_BEFORE", "precision", "DAY",
                        "provenance", Map.of("source", "Original package", "reference", "package:cutover-date-label"))));
        assertThat(lotResponse.statusCode()).as(lotResponse.body()).isEqualTo(201);
        UUID lot = UUID.fromString(tree(lotResponse).path("id").asString());
        var statusEvidence = owner.writeJson("POST", "/api/v1/organizations/" + organization + "/lots/" + lot
                + "/safety-status-evidence", Map.of("requestId", UUID.randomUUID(), "expectedVersion", 0,
                        "reason", "Reviewed current supplier safety notice", "recallState", "NOT_REPORTED",
                        "damageState", "NOT_REPORTED", "provenance",
                        Map.of("source", "Supplier safety notice", "reference", "supplier:cutover-status")));
        assertThat(statusEvidence.statusCode()).as(statusEvidence.body()).isEqualTo(201);

        UUID operatorMembership = membershipId(organization, operator.id);
        jdbc.sql("INSERT INTO stockrescue.store_grant(id,org_id,membership_id,store_id,role) VALUES (:id,:org,:membership,:store,'INVENTORY_OPERATOR')")
                .param("id", UUID.randomUUID()).param("org", organization).param("membership", operatorMembership)
                .param("store", cutoverStore).update();
        UUID scopedSource = registerSource(owner, organization, cutoverStore, "cutover-business-source");
        var cutoverAt = OffsetDateTime.now(ZoneId.of("Europe/Warsaw")).minusMinutes(1).withNano(0);
        LocalDate cutoverDate = cutoverAt.toLocalDate();
        var opening = prepareOpeningRun(owner, organization, scopedSource, cutoverStore, cutoverAt,
                "cutover-count-2026-11", "CUTOVER-STORE,CUTOVER-BAKERY,CUTOVER-LOT-01,A-01,100," + cutoverDate + ",count:row-1\r\n"
                        + "CUTOVER-STORE,CUTOVER-BAKERY,CUTOVER-LOT-01,A-02,0," + cutoverDate + ",count:row-2");
        var ownerApproval = owner.writeJson("POST", runPath(organization, opening.runId()) + "/cutover-approval",
                Map.of("previewSha256", opening.previewSha256(), "confirmed", true));
        assertProblem(ownerApproval, 409, "IMPORT_CONFLICT");
        var approved = approver.writeJson("POST", runPath(organization, opening.runId()) + "/cutover-approval",
                Map.of("previewSha256", opening.previewSha256(), "confirmed", true));
        assertThat(approved.statusCode()).as(approved.body()).isEqualTo(200);
        assertThat(tree(approved).path("status").asString()).isEqualTo("READY_TO_COMMIT");

        var cutoverOperator = operator.browser();
        String receiptPath = "/api/v1/organizations/" + organization + "/stores/" + cutoverStore + "/inventory/receipts";
        var beforeCutoverReceipt = cutoverOperator.writeJson("POST", receiptPath,
                inventoryReceipt(firstLocation, product, lot, 0, "receipt-before-opening"));
        assertProblem(beforeCutoverReceipt, 409, "INVENTORY_CONFLICT");
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.stock_position WHERE org_id=:org AND store_id=:store")
                .param("org", organization).param("store", cutoverStore).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.stock_movement WHERE org_id=:org AND store_id=:store")
                .param("org", organization).param("store", cutoverStore).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.goods_receipt WHERE org_id=:org AND store_id=:store")
                .param("org", organization).param("store", cutoverStore).query(Long.class).single()).isZero();

        var competingApprover = new Browser(otherAdmin.id);
        double importEventsHandledBeforeCutover=messagingMetrics.dataImportHandledCount();
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        java.util.List<HttpResponse<String>> activations;
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> activateAfterBarrier(approver, opening.runId(), ready, start));
            var second = workers.submit(() -> activateAfterBarrier(competingApprover, opening.runId(), ready, start));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            activations = java.util.List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
        } finally {
            start.countDown();
        }
        var firstActivation = activations.stream().filter(response -> response.statusCode() == 201).findFirst().orElseThrow();
        var replayedActivation = activations.stream().filter(response -> response.statusCode() == 200).findFirst().orElseThrow();
        var staleReceipt = cutoverOperator.writeJson("POST", receiptPath,
                inventoryReceipt(firstLocation, product, lot, 99, "receipt-after-opening-with-stale-version"));
        assertThat(firstActivation.statusCode()).as(firstActivation.body()).isEqualTo(201);
        assertProblem(staleReceipt, 409, "INVENTORY_CONFLICT");
        assertThat(replayedActivation.statusCode()).as(replayedActivation.body()).isEqualTo(200);
        assertThat(tree(replayedActivation).path("idempotentReplay").asBoolean()).isTrue();
        var activated = tree(firstActivation);
        assertThat(activated.path("status").asString()).isEqualTo("RECONCILED");
        assertThat(activated.path("outcome").path("physicalUnits").asLong()).isEqualTo(100);
        assertThat(activated.path("outcome").path("reconciliationSeverity").asString()).isEqualTo("CLEAN");
        assertThat(jdbc.sql("SELECT p.on_hand FROM stockrescue.stock_position p JOIN stockrescue.storage_location l "
                + "ON l.org_id=p.org_id AND l.store_id=p.store_id AND l.id=p.location_id "
                + "WHERE p.org_id=:org AND p.store_id=:store ORDER BY l.code")
                .param("org", organization).param("store", cutoverStore).query(Long.class).list()).containsExactly(100L, 0L);
        assertThat(jdbc.sql("SELECT delta_on_hand FROM stockrescue.stock_movement_line l JOIN stockrescue.stock_movement m "
                + "ON m.org_id=l.org_id AND m.store_id=l.store_id AND m.id=l.movement_id "
                + "WHERE m.org_id=:org AND m.store_id=:store AND m.operation='OPENING_BALANCE' ORDER BY l.delta_on_hand DESC")
                .param("org", organization).param("store", cutoverStore).query(Long.class).list()).containsExactly(100L, 0L);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_cutover_count_line WHERE org_id=:org AND store_id=:store")
                .param("org", organization).param("store", cutoverStore).query(Long.class).single()).isEqualTo(2);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_cutover_activation WHERE org_id=:org AND store_id=:store")
                .param("org", organization).param("store", cutoverStore).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.stock_movement WHERE org_id=:org AND store_id=:store AND operation='OPENING_BALANCE'")
                .param("org", organization).param("store", cutoverStore).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.goods_receipt WHERE org_id=:org AND store_id=:store")
                .param("org", organization).param("store", cutoverStore).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.inventory_command_receipt WHERE org_id=:org AND store_id=:store AND operation='OPENING_BALANCE'")
                .param("org", organization).param("store", cutoverStore).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.inventory_outbox_event WHERE org_id=:org AND store_id=:store AND movement_id=:movement")
                .param("org", organization).param("store", cutoverStore)
                .param("movement", UUID.fromString(activated.path("outcome").path("movementId").asString()))
                .query(Long.class).single()).isEqualTo(2);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_outbox_event WHERE org_id=:org AND run_id=:run AND event_type='ImportActivated'")
                .param("org", organization).param("run", opening.runId()).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org AND resource_type='opening-cutover' "
                + "AND resource_id=:run AND action IN ('OPENING_CUTOVER_APPROVED','STOCK_OPENING_BALANCE_POSTED','OPENING_CUTOVER_ACTIVATED')")
                .param("org", organization).param("run", opening.runId()).query(Long.class).single()).isEqualTo(3);

        UUID importEventId=jdbc.sql("SELECT id FROM stockrescue.data_import_outbox_event WHERE org_id=:org AND run_id=:run")
                .param("org",organization).param("run",opening.runId()).query(UUID.class).single();
        var importEvent=dataImportOutbox.find(importEventId);
        var decodedEvent=dataImportEventCodec.fromOutbox(importEvent);
        assertThat(decodedEvent.aggregateId()).isEqualTo(opening.runId());
        assertThat(decodedEvent.aggregateVersion()).isEqualTo(jdbc.sql(
                "SELECT version FROM stockrescue.data_import_run WHERE org_id=:org AND id=:run")
                .param("org",organization).param("run",opening.runId()).query(Long.class).single());
        String tenantSpoof=importEvent.payload().replace(organization.toString(),otherOrganization.toString());
        assertThatThrownBy(()->dataImportEvents.process(tenantSpoof)).isInstanceOf(
                com.stockrescue.dataimports.messaging.DataImportEventContractException.class)
                .extracting("code").isEqualTo("TENANT_OR_AGGREGATE_MISMATCH");
        String unsupportedSchema=importEvent.payload().replace("\"schemaVersion\": 1","\"schemaVersion\": 2");
        assertThatThrownBy(()->dataImportEvents.process(unsupportedSchema)).isInstanceOf(
                com.stockrescue.dataimports.messaging.DataImportEventContractException.class)
                .extracting("code").isEqualTo("UNSUPPORTED_SCHEMA_VERSION");
        String staleAggregate=importEvent.payload().replace("\"aggregateVersion\": "+decodedEvent.aggregateVersion(),
                "\"aggregateVersion\": "+(decodedEvent.aggregateVersion()-1));
        assertThatThrownBy(()->dataImportEvents.process(staleAggregate)).isInstanceOf(
                com.stockrescue.dataimports.messaging.DataImportEventContractException.class)
                .extracting("code").isEqualTo("TENANT_OR_AGGREGATE_MISMATCH");
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_event_inbox WHERE org_id=:org AND run_id=:run")
                .param("org",organization).param("run",opening.runId()).query(Long.class).single()).isZero();
        var deliveryPath="/api/v1/organizations/"+organization+"/data-imports/runs/"+opening.runId()+"/event-delivery";
        UUID leaseOwner=UUID.randomUUID();
        assertThat(jdbc.sql("UPDATE stockrescue.data_import_outbox_delivery SET lease_owner=:owner,"
                +"lease_until=clock_timestamp()+interval '30 seconds',claim_version=claim_version+1,attempt_count=attempt_count+1 "
                +"WHERE event_id=:event AND published_at IS NULL AND parked_at IS NULL AND lease_owner IS NULL")
                .param("owner",leaseOwner).param("event",importEventId).update()).isEqualTo(1);
        var poisonedClaim=dataImportOutbox.find(importEventId);
        var staleClaim=new DataImportOutboxRepository.OutboxEvent(poisonedClaim.id(),poisonedClaim.organizationId(),
                poisonedClaim.runId(),poisonedClaim.eventType(),poisonedClaim.schemaVersion(),poisonedClaim.payload(),
                poisonedClaim.correlationId(),poisonedClaim.occurredAt(),poisonedClaim.leaseOwner(),
                poisonedClaim.claimVersion()-1,poisonedClaim.attemptCount(),poisonedClaim.leaseUntil());
        assertThat(dataImportOutbox.park(staleClaim,"SCHEMA_UNSUPPORTED")).isFalse();
        assertThat(dataImportOutbox.park(poisonedClaim,"SCHEMA_UNSUPPORTED")).isTrue();
        var parkedView=approver.get(deliveryPath);
        assertThat(parkedView.statusCode()).isEqualTo(200);
        assertThat(tree(parkedView).path("deliveryStatus").asString()).isEqualTo("PARKED");
        UUID redriveRequestId=UUID.randomUUID();
        var redrivePath=deliveryPath+"/redrives";
        var redriveBody=Map.of("requestId",redriveRequestId,
                "expectedClaimVersion",tree(parkedView).path("claimVersion").asLong(),
                "expectedAttemptCount",tree(parkedView).path("attemptCount").asInt(),
                "sourceFingerprint",tree(parkedView).path("sourceFingerprint").asString(),
                "reason","Recover the approved import activation event",
                "evidenceReference","incident:import-activation-delivery");
        assertProblem(cutoverOperator.writeJson("POST",redrivePath,redriveBody),403,"ACCESS_DENIED");
        var staleRedrive=new java.util.LinkedHashMap<>(redriveBody);
        staleRedrive.put("expectedClaimVersion",tree(parkedView).path("claimVersion").asLong()+1);
        assertProblem(approver.writeJson("POST",redrivePath,staleRedrive),409,"IMPORT_CONFLICT");
        var acceptedRedrive=approver.writeJson("POST",redrivePath,redriveBody);
        assertThat(acceptedRedrive.statusCode()).as(acceptedRedrive.body()).isEqualTo(200);
        assertThat(tree(acceptedRedrive).path("state").asString()).isEqualTo("RETRYING");
        assertThat(tree(approver.writeJson("POST",redrivePath,redriveBody))).isEqualTo(tree(acceptedRedrive));
        var conflictingRedrive=new java.util.LinkedHashMap<>(redriveBody);
        conflictingRedrive.put("reason","Changed reason for the same idempotency key");
        assertProblem(approver.writeJson("POST",redrivePath,conflictingRedrive),409,"IMPORT_CONFLICT");
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org "
                +"AND resource_id=:event AND action='IMPORT_OUTBOX_REDRIVE_REQUESTED'")
                .param("org",organization).param("event",importEventId).query(Long.class).single()).isEqualTo(1);
        int pendingImports=jdbc.sql("SELECT count(*) FROM stockrescue.data_import_outbox_delivery "
                +"WHERE published_at IS NULL AND parked_at IS NULL").query(Integer.class).single();
        for(int attempt=0;attempt<=pendingImports;attempt++) {
            outboxRelay.dispatchOnce();
            if("PUBLISHED".equals(dataImportOutbox.status(organization,opening.runId()).state())) break;
        }
        await().atMost(Duration.ofSeconds(20)).untilAsserted(()->{
            assertThat(dataImportOutbox.status(organization,opening.runId()).state()).isEqualTo("PUBLISHED");
            assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_event_inbox WHERE org_id=:org AND run_id=:run")
                    .param("org",organization).param("run",opening.runId()).query(Long.class).single()).isEqualTo(1);
            assertThat(messagingMetrics.dataImportHandledCount()).isGreaterThan(importEventsHandledBeforeCutover);
        });
        assertThat(dataImportEvents.process(importEvent.payload())).isEqualTo(DataImportEventProcessor.Outcome.DUPLICATE);
        var deliveryView=approver.get(deliveryPath);
        assertThat(deliveryView.statusCode()).isEqualTo(200);
        assertThat(tree(deliveryView).path("businessStatus").asString()).isEqualTo("RECONCILED");
        assertThat(tree(deliveryView).path("deliveryStatus").asString()).isEqualTo("PUBLISHED");

        var replay = approver.writeJson("POST", runPath(organization, opening.runId()) + "/activate", Map.of());
        assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
        assertThat(tree(replay).path("idempotentReplay").asBoolean()).isTrue();
        assertThat(jdbc.sql("SELECT sum(on_hand) FROM stockrescue.stock_position WHERE org_id=:org AND store_id=:store")
                .param("org", organization).param("store", cutoverStore).query(Long.class).single()).isEqualTo(100L);

        var history = prepareRun(owner, organization, scopedSource, cutoverStore, "DAILY_SALES",
                "store,sku,local_date,sold_quantity,source_reference",
                "CUTOVER-STORE,CUTOVER-BAKERY," + cutoverDate + ",340,sales:cutover-history");
        var historyActivation = owner.writeJson("POST", runPath(organization, history.runId()) + "/activate", Map.of());
        assertThat(historyActivation.statusCode()).as(historyActivation.body()).isEqualTo(201);
        assertThat(jdbc.sql("SELECT sum(on_hand) FROM stockrescue.stock_position WHERE org_id=:org AND store_id=:store")
                .param("org", organization).param("store", cutoverStore).query(Long.class).single()).isEqualTo(100L);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.stock_movement WHERE org_id=:org AND store_id=:store")
                .param("org", organization).param("store", cutoverStore).query(Long.class).single()).isEqualTo(1);

        UUID positivePosition = jdbc.sql("SELECT id FROM stockrescue.stock_position WHERE org_id=:org AND store_id=:store AND on_hand=100")
                .param("org", organization).param("store", cutoverStore).query(UUID.class).single();
        var salePath = "/api/v1/organizations/" + organization + "/stores/" + cutoverStore
                + "/inventory/positions/" + positivePosition + "/sales";
        var sold = operator.browser().writeJson("POST", salePath, Map.of("requestId", UUID.randomUUID(),
                "expectedVersion", 1, "quantity", 5, "reason", "Recorded sale after opening reconciliation",
                "evidenceReference", "sale:opening-cutover-gate"));
        assertThat(sold.statusCode()).as(sold.body()).isEqualTo(200);
        assertThat(jdbc.sql("SELECT sum(on_hand) FROM stockrescue.stock_position WHERE org_id=:org AND store_id=:store")
                .param("org", organization).param("store", cutoverStore).query(Long.class).single()).isEqualTo(95L);

        var secondOpening = prepareOpeningRun(owner, organization, scopedSource, cutoverStore, cutoverAt,
                "second-cutover-count", "CUTOVER-STORE,CUTOVER-BAKERY,CUTOVER-LOT-01,A-01,100," + cutoverDate + ",count:replacement-row");
        var secondApproval = approver.writeJson("POST", runPath(organization, secondOpening.runId()) + "/cutover-approval",
                Map.of("previewSha256", secondOpening.previewSha256(), "confirmed", true));
        assertThat(secondApproval.statusCode()).as(secondApproval.body()).isEqualTo(200);
        assertProblem(approver.writeJson("POST", runPath(organization, secondOpening.runId()) + "/activate", Map.of()),
                409, "IMPORT_CONFLICT");
        assertThat(jdbc.sql("SELECT sum(on_hand) FROM stockrescue.stock_position WHERE org_id=:org AND store_id=:store")
                .param("org", organization).param("store", cutoverStore).query(Long.class).single()).isEqualTo(95L);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.stock_movement WHERE org_id=:org AND store_id=:store AND operation='OPENING_BALANCE'")
                .param("org", organization).param("store", cutoverStore).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void lotActivationUsesCurrentOperatorEvidenceAndRevokedStoreGrantBlocksAnotherRun() throws Exception {
        var owner = admin.browser();
        var catalogSource = registerSource(owner, organization);
        var importedProduct = prepareRun(owner, organization, catalogSource, null, "PRODUCTS", PRODUCT_HEADERS,
                "LOT-MILK,Milk for lots,EA,BEST_BEFORE,CHILLED,DAIRY,REFRIGERATION_REQUIRED,SUPPLIER_DOCUMENT,synthetic-product-sheet,Reviewed synthetic product evidence");
        assertThat(owner.writeJson("POST", runPath(organization, importedProduct.runId()) + "/activate", Map.of()).statusCode())
                .isEqualTo(201);
        UUID productId = jdbc.sql("SELECT id FROM stockrescue.product WHERE org_id=:org AND sku_normalized='LOT-MILK'")
                .param("org", organization).query(UUID.class).single();
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.food_safety_product_classification_confirmation WHERE org_id=:org AND product_id=:product")
                .param("org", organization).param("product", productId).query(Long.class).single()).isZero();
        UUID operatorMembership = membershipId(organization, operator.id);
        jdbc.sql("UPDATE stockrescue.store_grant SET role='STORE_MANAGER' WHERE org_id=:org AND store_id=:store AND membership_id=:membership")
                .param("org", organization).param("store", store).param("membership", operatorMembership).update();
        var sourceResponse = owner.writeJson("POST", sourcesPath(organization), Map.of("sourceKey", "lot-fixture-source",
                "kind", "SPREADSHEET", "displayName", "Synthetic lot source", "storeId", store));
        assertThat(sourceResponse.statusCode()).as(sourceResponse.body()).isEqualTo(201);
        UUID sourceId = UUID.fromString(tree(sourceResponse).path("id").asString());
        String lotHeaders = "sku,manufacturer_lot,date_label,date_precision,date_marking_type,provenance,identity_state,manufacturer_identity_key,manufacturer_source,manufacturer_reference,manufacturer_verified,date_source,date_reference,supplier_name,supplier_reference,source_evidence_reference";
        var lotOperator = operator.browser();
        String lotRow = "LOT-MILK,LOT-2027-A,2027-04-30,DAY,USE_BY,Supplier lot sheet,CANDIDATE,,Supplier document,,false,Package label,expiry-panel,Synthetic Supplier,delivery-17,lot-row-17";
        var unclassifiedRun = stageRun(lotOperator, organization, sourceId, store, "LOTS", lotHeaders, lotRow);
        var unclassifiedValidation = lotOperator.writeJson("POST", runPath(organization, unclassifiedRun.runId()) + "/validation", Map.of());
        assertThat(unclassifiedValidation.statusCode()).as(unclassifiedValidation.body()).isEqualTo(200);
        assertThat(tree(unclassifiedValidation).path("blockingCount").asInt()).isPositive();
        assertThat(lotOperator.get(runPath(organization, unclassifiedRun.runId()) + "/issues?validationRevision=1&limit=10").body())
                .contains("PRODUCT_CLASSIFICATION_EVIDENCE_REQUIRED");
        MDC.put("correlationId", UUID.randomUUID().toString());
        try {
            classifications.confirm(admin.id, organization, productId,
                    new FoodSafetyProductClassificationConfirmationSubmission(UUID.randomUUID(), 0, ProductCategory.DAIRY,
                            TemperatureClass.CHILLED, ProductProfile.REFRIGERATION_REQUIRED, SourceType.ORIGINAL_PACKAGE,
                            "synthetic-package-label", "Reviewed synthetic package storage evidence"));
        } finally {
            MDC.remove("correlationId");
        }
        var prepared = prepareRun(lotOperator, organization, sourceId, store, "LOTS", lotHeaders,
                lotRow);

        var activated = lotOperator.writeJson("POST", runPath(organization, prepared.runId()) + "/activate", Map.of());
        assertThat(activated.statusCode()).as(activated.body()).isEqualTo(201);
        UUID lotId = jdbc.sql("SELECT id FROM stockrescue.manufacturer_lot WHERE org_id=:org AND product_id=:product AND lot_code='LOT-2027-A'")
                .param("org", organization).param("product", productId).query(UUID.class).single();
        var lotSafety = jdbc.sql("SELECT identity_state,recall_state,damage_state,manufacturer_identity_key FROM stockrescue.manufacturer_lot WHERE org_id=:org AND id=:lot")
                .param("org", organization).param("lot", lotId)
                .query((row, index) -> new LotSafety(row.getString("identity_state"), row.getString("recall_state"),
                        row.getString("damage_state"), row.getString("manufacturer_identity_key"))).single();
        assertThat(lotSafety.identityState()).isEqualTo("CANDIDATE");
        assertThat(lotSafety.recallState()).isEqualTo("UNKNOWN");
        assertThat(lotSafety.damageState()).isEqualTo("UNKNOWN");
        assertThat(lotSafety.manufacturerIdentityKey()).isNull();
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.consignment_evidence WHERE org_id=:org AND lot_id=:lot AND store_id=:store AND supplier_reference='delivery-17' AND provenance_reference='lot-row-17'")
                .param("org", organization).param("lot", lotId).param("store", store).query(Long.class).single()).isEqualTo(1);
        assertThat(count("stock_position", organization)).isZero();
        assertThat(count("stock_movement", organization)).isZero();
        assertThat(count("goods_receipt", organization)).isZero();

        var deniedRun = prepareRun(lotOperator, organization, sourceId, store, "LOTS", lotHeaders,
                "LOT-MILK,LOT-2027-B,2027-04-30,DAY,USE_BY,Supplier lot sheet,CANDIDATE,,Supplier document,,false,Package label,expiry-panel,Synthetic Supplier,delivery-18,lot-row-18");
        jdbc.sql("UPDATE stockrescue.store_grant SET state='REVOKED',revoked_at=clock_timestamp(),version=version+1 WHERE org_id=:org AND store_id=:store AND membership_id=:membership")
                .param("org", organization).param("store", store).param("membership", operatorMembership).update();
        assertProblem(lotOperator.writeJson("POST", runPath(organization, deniedRun.runId()) + "/activate", Map.of()),
                404, "RESOURCE_NOT_FOUND");
        assertThat(count("manufacturer_lot", organization)).isEqualTo(1);
        assertThat(jdbc.sql("SELECT status FROM stockrescue.data_import_run WHERE org_id=:org AND id=:run")
                .param("org", organization).param("run", deniedRun.runId()).query(String.class).single()).isEqualTo("READY_TO_COMMIT");
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_activation_outcome WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", deniedRun.runId()).query(Long.class).single()).isZero();
    }

    @Test
    void failureOnFinalProductRowRollsBackCanonicalWritesProvenanceAuditOutcomeAndOutbox() throws Exception {
        var browser = admin.browser();
        var sourceId = registerSource(browser, organization);
        var prepared = prepareRun(browser, organization, sourceId, null, "PRODUCTS", PRODUCT_HEADERS,
                "ROLLBACK-1,First product,EA,BEST_BEFORE,CHILLED,DAIRY,REFRIGERATION_REQUIRED,SUPPLIER_DOCUMENT,evidence-1,Reviewed package evidence\r\n"
                        + "ROLLBACK-2,Second product,EA,BEST_BEFORE,CHILLED,DAIRY,REFRIGERATION_REQUIRED,SUPPLIER_DOCUMENT,evidence-2,Reviewed package evidence");
        var calls = new AtomicInteger();
        doAnswer(invocation -> {
            if (calls.incrementAndGet() == 2) throw new CatalogFailure(CatalogFailure.Kind.CONFLICT);
            return invocation.callRealMethod();
        }).when(products).createForImport(any(UUID.class), any(UUID.class), any(UUID.class), any(ProductData.class));

        var failed = browser.writeJson("POST", runPath(organization, prepared.runId()) + "/activate", Map.of());
        assertProblem(failed, 409, "IMPORT_CONFLICT");
        assertThat(calls.get()).isEqualTo(2);
        assertThat(count("product", organization)).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_source_identity WHERE org_id=:org AND source_id=:source AND dataset_type='PRODUCTS'")
                .param("org", organization).param("source", sourceId).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_provenance p JOIN stockrescue.data_import_run r ON r.org_id=p.org_id AND r.id=p.run_id WHERE r.org_id=:org AND r.id=:run")
                .param("org", organization).param("run", prepared.runId()).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_identity_binding b JOIN stockrescue.data_import_source_identity i ON i.org_id=b.org_id AND i.id=b.source_identity_id WHERE i.org_id=:org AND i.source_id=:source")
                .param("org", organization).param("source", sourceId).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_activation_outcome WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", prepared.runId()).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_outbox_event WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", prepared.runId()).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org AND resource_type='product' AND action='PRODUCT_CREATED'")
                .param("org", organization).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT status FROM stockrescue.data_import_run WHERE org_id=:org AND id=:run")
                .param("org", organization).param("run", prepared.runId()).query(String.class).single()).isEqualTo("READY_TO_COMMIT");
    }

    @Test
    void historicalSalesAndAvailabilityPreserveLocalDatesProvenanceAndInventory() throws Exception {
        var browser = admin.browser();
        var catalogSource = registerSource(browser, organization);
        var productRun = prepareRun(browser, organization, catalogSource, null, "PRODUCTS", PRODUCT_HEADERS,
                "HISTORY-MILK,Historical milk,EA,BEST_BEFORE,CHILLED,DAIRY,REFRIGERATION_REQUIRED,SUPPLIER_DOCUMENT,history-product-sheet,Reviewed package evidence");
        assertThat(browser.writeJson("POST", runPath(organization, productRun.runId()) + "/activate", Map.of()).statusCode())
                .isEqualTo(201);
        UUID productId = jdbc.sql("SELECT id FROM stockrescue.product WHERE org_id=:org AND sku_normalized='HISTORY-MILK'")
                .param("org", organization).query(UUID.class).single();
        jdbc.sql("UPDATE stockrescue.store SET zone_id='Europe/Warsaw',version=version+1 WHERE org_id=:org AND id=:store")
                .param("org", organization).param("store", store).update();
        var historySourceResponse = browser.writeJson("POST", sourcesPath(organization), Map.of(
                "sourceKey", "history-fixture-source", "kind", "SPREADSHEET", "displayName", "Historical observations", "storeId", store));
        assertThat(historySourceResponse.statusCode()).as(historySourceResponse.body()).isEqualTo(201);
        UUID historySource = UUID.fromString(tree(historySourceResponse).path("id").asString());
        var inventoryBefore = inventoryCounts();

        String salesHeaders = "store,sku,local_date,sold_quantity,source_reference";
        String salesRow = "IMPORT-A,HISTORY-MILK,2026-03-29,0,daily-report-2026-03-29";
        var firstSalesRun = prepareRun(browser, organization, historySource, store, "DAILY_SALES", salesHeaders, salesRow);
        var firstActivation = browser.writeJson("POST", runPath(organization, firstSalesRun.runId()) + "/activate", Map.of());
        assertThat(firstActivation.statusCode()).as(firstActivation.body()).isEqualTo(201);
        assertThat(tree(firstActivation).path("outcome").path("observationCount").asInt()).isEqualTo(1);
        assertThat(tree(firstActivation).path("outcome").path("createdCount").asInt()).isEqualTo(1);
        var firstActivationReplay = browser.writeJson("POST", runPath(organization, firstSalesRun.runId()) + "/activate", Map.of());
        assertThat(tree(firstActivationReplay).path("idempotentReplay").asBoolean()).isTrue();
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_outbox_event WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", firstSalesRun.runId()).query(Long.class).single()).isEqualTo(1);

        String salesPath = salesHistoryPath(organization, store, "DAILY_SALES");
        var firstPage = browser.get(salesPath + "?fromDate=2026-03-29&toDate=2026-03-29&limit=10");
        assertThat(firstPage.statusCode()).as(firstPage.body()).isEqualTo(200);
        var firstObservation = tree(firstPage).path("items").get(0);
        assertThat(firstObservation.path("businessDate").asString()).isEqualTo("2026-03-29");
        assertThat(firstObservation.path("storeTimezone").asString()).isEqualTo("Europe/Warsaw");
        assertThat(firstObservation.path("soldQuantity").asLong()).isZero();
        assertThat(firstObservation.path("quality").asString()).isEqualTo("SOURCE_REPORTED");
        assertThat(firstObservation.path("sourceRunId").asString()).isEqualTo(firstSalesRun.runId().toString());
        assertThat(firstObservation.path("sourceRecordNumber").asInt()).isEqualTo(1);
        assertThat(firstObservation.path("sourceProvenanceRevision").asInt()).isEqualTo(1);
        var firstKnownAt = java.time.Instant.parse(firstObservation.path("knownAt").asString());
        var beforeFirstKnowledge = browser.get(salesPath + "?fromDate=2026-03-29&toDate=2026-03-29&asKnownAt="
                + firstKnownAt.minusNanos(1_000) + "&limit=10");
        assertThat(tree(beforeFirstKnowledge).path("items").size()).isZero();
        var absentDay = browser.get(salesPath + "?fromDate=2026-03-30&toDate=2026-03-30&limit=10");
        assertThat(tree(absentDay).path("items").size()).isZero();

        var replaySourceRun = prepareRun(browser, organization, historySource, store, "DAILY_SALES", salesHeaders, salesRow);
        var replayActivation = browser.writeJson("POST", runPath(organization, replaySourceRun.runId()) + "/activate", Map.of());
        assertThat(replayActivation.statusCode()).as(replayActivation.body()).isEqualTo(201);
        assertThat(tree(replayActivation).path("outcome").path("createdCount").asInt()).isZero();
        assertThat(tree(replayActivation).path("outcome").path("reusedCount").asInt()).isEqualTo(1);
        UUID observationId = UUID.fromString(firstObservation.path("id").asString());
        UUID sourceIdentityId = UUID.fromString(firstObservation.path("sourceIdentityId").asString());
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.sales_history_revision WHERE org_id=:org AND observation_id=:id")
                .param("org", organization).param("id", observationId).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_provenance WHERE org_id=:org AND source_identity_id=:identity")
                .param("org", organization).param("identity", sourceIdentityId).query(Long.class).single()).isEqualTo(2);

        var lateRun = prepareRun(browser, organization, historySource, store, "DAILY_SALES", salesHeaders,
                "IMPORT-A,HISTORY-MILK,2026-03-27,3,daily-report-2026-03-27");
        assertThat(browser.writeJson("POST", runPath(organization, lateRun.runId()) + "/activate", Map.of()).statusCode()).isEqualTo(201);
        var chronology = browser.get(salesPath + "?fromDate=2026-03-27&toDate=2026-03-29&limit=10");
        assertThat(tree(chronology).path("items").get(0).path("businessDate").asString()).isEqualTo("2026-03-29");
        assertThat(tree(chronology).path("items").get(1).path("businessDate").asString()).isEqualTo("2026-03-27");
        var firstHistoryPage = browser.get(salesPath + "?fromDate=2026-03-27&toDate=2026-03-29&limit=1");
        assertThat(tree(firstHistoryPage).path("items").size()).isEqualTo(1);
        assertThat(tree(firstHistoryPage).path("hasMore").asBoolean()).isTrue();
        String cursorId = tree(firstHistoryPage).path("items").get(0).path("id").asString();
        var nextHistoryPage = browser.get(salesPath + "?fromDate=2026-03-27&toDate=2026-03-29&afterDate=2026-03-29&afterId="
                + cursorId + "&limit=1");
        assertThat(tree(nextHistoryPage).path("items").get(0).path("businessDate").asString()).isEqualTo("2026-03-27");
        assertThat(tree(nextHistoryPage).path("hasMore").asBoolean()).isFalse();
        var knowledgeSnapshot = browser.get(salesPath + "?fromDate=2026-03-27&toDate=2026-03-29&asKnownAt="
                + firstKnownAt + "&limit=10");
        assertThat(tree(knowledgeSnapshot).path("items").size()).isEqualTo(1);

        String availabilityHeaders = "store,sku,local_date,in_stock_flag,source_reference";
        var availabilityRun = prepareRun(browser, organization, historySource, store, "AVAILABILITY", availabilityHeaders,
                "IMPORT-A,HISTORY-MILK,2026-03-29,false,availability-check-2026-03-29\r\n"
                        + "IMPORT-A,HISTORY-MILK,2026-03-28,true,availability-check-2026-03-28");
        assertThat(browser.writeJson("POST", runPath(organization, availabilityRun.runId()) + "/activate", Map.of()).statusCode())
                .isEqualTo(201);
        var availability = browser.get(salesHistoryPath(organization, store, "AVAILABILITY")
                + "?fromDate=2026-03-29&toDate=2026-03-29&limit=10");
        assertThat(tree(availability).path("items").get(0).path("inStockFlag").asBoolean()).isFalse();
        var available = browser.get(salesHistoryPath(organization, store, "AVAILABILITY")
                + "?fromDate=2026-03-28&toDate=2026-03-28&limit=10");
        assertThat(tree(available).path("items").get(0).path("inStockFlag").asBoolean()).isTrue();

        var secondSourceResponse = browser.writeJson("POST", sourcesPath(organization), Map.of(
                "sourceKey", "overlapping-history-source", "kind", "SPREADSHEET", "displayName", "Overlapping history", "storeId", store));
        UUID secondSource = UUID.fromString(tree(secondSourceResponse).path("id").asString());
        var overlapRun = stageRun(browser, organization, secondSource, store, "DAILY_SALES", salesHeaders, salesRow);
        var overlapValidation = browser.writeJson("POST", runPath(organization, overlapRun.runId()) + "/validation", Map.of());
        assertThat(overlapValidation.statusCode()).isEqualTo(200);
        assertThat(tree(overlapValidation).path("blockingCount").asInt()).isPositive();
        assertThat(browser.get(runPath(organization, overlapRun.runId()) + "/issues?validationRevision=1&limit=20").body())
                .contains("HISTORY_SOURCE_OVERLAP");
        var changedSourceRun = stageRun(browser, organization, historySource, store, "DAILY_SALES", salesHeaders,
                "IMPORT-A,HISTORY-MILK,2026-03-29,1,daily-report-2026-03-29");
        var changedSourceValidation = browser.writeJson("POST", runPath(organization, changedSourceRun.runId()) + "/validation", Map.of());
        assertThat(tree(changedSourceValidation).path("blockingCount").asInt()).isPositive();
        assertThat(browser.get(runPath(organization, changedSourceRun.runId()) + "/issues?validationRevision=1&limit=20").body())
                .contains("HISTORY_CORRECTION_REQUIRED");
        var duplicateRun = stageRun(browser, organization, historySource, store, "DAILY_SALES", salesHeaders,
                "IMPORT-A,HISTORY-MILK,2026-03-28,4,duplicate-reference\r\nIMPORT-A,HISTORY-MILK,2026-03-28,4,duplicate-reference");
        var duplicateValidation = browser.writeJson("POST", runPath(organization, duplicateRun.runId()) + "/validation", Map.of());
        assertThat(tree(duplicateValidation).path("blockingCount").asInt()).isEqualTo(2);
        assertThat(browser.get(runPath(organization, duplicateRun.runId()) + "/issues?validationRevision=1&limit=20").body())
                .contains("DUPLICATE_LOGICAL_ROW");
        assertProblem(browser.writeJson("POST", runPath(organization, duplicateRun.runId()) + "/preview", Map.of()),
                409, "IMPORT_CONFLICT");

        var correction = Map.of("supersedesRevision", 1, "requestId", UUID.randomUUID().toString(),
                "soldQuantity", 2, "sourceReference", "approved-correction-2026-03-29", "reason", "Verified against signed daily report");
        String correctionPath = salesPath + "/" + observationId + "/corrections";
        var corrected = browser.writeJson("POST", correctionPath, correction);
        assertThat(corrected.statusCode()).as(corrected.body()).isEqualTo(200);
        assertThat(tree(corrected).path("observation").path("revision").asInt()).isEqualTo(2);
        assertThat(tree(corrected).path("observation").path("soldQuantity").asLong()).isEqualTo(2);
        assertThat(tree(corrected).path("observation").path("supersedesRevision").asInt()).isEqualTo(1);
        assertThat(tree(corrected).path("observation").path("quality").asString()).isEqualTo("CORRECTED");
        var correctedReplay = browser.writeJson("POST", correctionPath, correction);
        assertThat(tree(correctedReplay).path("idempotentReplay").asBoolean()).isTrue();
        var changedCorrectionReplay = new java.util.LinkedHashMap<String, Object>(correction);
        changedCorrectionReplay.put("soldQuantity", 4);
        assertProblem(browser.writeJson("POST", correctionPath, changedCorrectionReplay), 409, "IMPORT_CONFLICT");
        var asKnownBeforeCorrection = browser.get(salesPath + "?fromDate=2026-03-29&toDate=2026-03-29&asKnownAt="
                + firstKnownAt + "&limit=10");
        assertThat(tree(asKnownBeforeCorrection).path("items").get(0).path("soldQuantity").asLong()).isZero();
        var currentAfterCorrection = browser.get(salesPath + "?fromDate=2026-03-29&toDate=2026-03-29&limit=10");
        assertThat(tree(currentAfterCorrection).path("items").get(0).path("soldQuantity").asLong()).isEqualTo(2);

        assertProblem(new Browser().get(salesPath + "?fromDate=2026-03-29&toDate=2026-03-29"), 401, "AUTH_REQUIRED");
        assertProblem(analyst.browser().get(salesPath + "?fromDate=2026-03-29&toDate=2026-03-29"), 404, "RESOURCE_NOT_FOUND");
        assertThat(inventoryCounts()).isEqualTo(inventoryBefore);
        assertThat(count("sales_history_observation", organization)).isEqualTo(4);
    }

    @Test
    void assignedStoreOperatorCanPrepareOnlyTheSourceStore() throws Exception {
        var sourceResponse = admin.browser().writeJson("POST", sourcesPath(organization), Map.of(
                "sourceKey", "store-fixture-source", "kind", "SPREADSHEET", "displayName", "Synthetic store fixture", "storeId", store));
        assertThat(sourceResponse.statusCode()).as(sourceResponse.body()).isEqualTo(201);
        UUID sourceId = UUID.fromString(tree(sourceResponse).path("id").asString());
        byte[] csv = "externalId,lotCode\nSKU-1,LOT-1\n".getBytes(StandardCharsets.UTF_8);

        var prepared = operator.browser().uploadStore(organization, sourceId, store, UUID.randomUUID(), csv);
        assertThat(prepared.statusCode()).as(prepared.body()).isEqualTo(201);
        assertThat(tree(prepared).path("run").path("dataset").asString()).isEqualTo("LOTS");

        var wrongStore = operator.browser().uploadStore(organization, sourceId, otherStore, UUID.randomUUID(), csv);
        assertProblem(wrongStore, 404, "RESOURCE_NOT_FOUND");
        assertThat(count("data_import_run", organization)).isEqualTo(1);

        jdbc.sql("""
                UPDATE stockrescue.store_grant SET state='REVOKED',revoked_at=clock_timestamp(),version=version+1
                WHERE org_id=:org AND store_id=:store AND membership_id=(
                    SELECT id FROM stockrescue.membership WHERE org_id=:org AND user_id=:actor)
                """).param("org", organization).param("store", store).param("actor", operator.id).update();
        assertProblem(operator.browser().get(runPath(organization,
                UUID.fromString(tree(prepared).path("run").path("runId").asString()))), 404, "RESOURCE_NOT_FOUND");
    }

    @Test
    void concurrentUploadsSerializeOrganizationQuotaWithoutPartialRuns() throws Exception {
        var browser = admin.browser();
        var sourceId = registerSource(browser, organization);
        jdbc.sql("UPDATE stockrescue.data_import_storage_usage SET raw_bytes=:bytes WHERE org_id=:org")
                .param("bytes", 1_073_741_824L - VALID_CSV.length).param("org", organization).update();
        var csrf = tree(browser.get("/api/v1/auth/csrf")).path("token").asString();
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> uploadAfterBarrier(browser, sourceId, csrf, ready, start));
            var second = workers.submit(() -> uploadAfterBarrier(browser, sourceId, csrf, ready, start));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            var responses = java.util.List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
            assertThat(responses.stream().filter(response -> response.statusCode() == 201).toList()).hasSize(1);
            var rejected = responses.stream().filter(response -> response.statusCode() == 409).toList();
            assertThat(rejected).hasSize(1);
            assertProblem(rejected.getFirst(), 409, "IMPORT_QUOTA_EXCEEDED");
        } finally {
            start.countDown();
        }
        assertThat(count("data_import_run", organization)).isEqualTo(1);
        assertThat(count("data_import_file", organization)).isEqualTo(1);
        assertThat(jdbc.sql("SELECT raw_bytes FROM stockrescue.data_import_storage_usage WHERE org_id=:org")
                .param("org", organization).query(Long.class).single()).isEqualTo(1_073_741_824L);
    }

    @Test
    void stagingQuotaFailureRollsBackRunAndPreviouslyWrittenSourceBytes() throws Exception {
        var browser = admin.browser();
        var sourceId = registerSource(browser, organization);
        jdbc.sql("UPDATE stockrescue.data_import_storage_usage SET staged_bytes=2147483648 WHERE org_id=:org")
                .param("org", organization).update();

        var rejected = browser.upload(organization, sourceId, UUID.randomUUID(), VALID_CSV, true);
        assertProblem(rejected, 409, "IMPORT_QUOTA_EXCEEDED");
        assertThat(count("data_import_run", organization)).isZero();
        assertThat(count("data_import_file", organization)).isZero();
        assertThat(count("data_import_staging_row", organization)).isZero();
        assertThat(jdbc.sql("SELECT raw_bytes FROM stockrescue.data_import_storage_usage WHERE org_id=:org")
                .param("org", organization).query(Long.class).single()).isZero();
    }

    @Test
    void activationAcceptsTheConfiguredMaximumAndRejectsOneMoreRecord() throws Exception {
        var browser = admin.browser();
        var sourceId = registerSource(browser, organization);
        var overLimit = prepareRun(browser, organization, sourceId, null, "PRODUCTS", PRODUCT_HEADERS,
                capacityProductRows(501));
        var rejected = browser.writeJson("POST", runPath(organization, overLimit.runId()) + "/activate", Map.of());
        assertProblem(rejected, 422, "IMPORT_INVALID_CSV");
        assertThat(count("product", organization)).isZero();

        String maximumRows = capacityProductRows(500);
        int fileBytes = (PRODUCT_HEADERS + "\r\n" + maximumRows + "\r\n").getBytes(StandardCharsets.UTF_8).length;
        assertThat(fileBytes).isLessThan(TEST_UPLOAD_LIMIT);
        long preparationStarted = System.nanoTime();
        var maximum = prepareRun(browser, organization, sourceId, null, "PRODUCTS", PRODUCT_HEADERS, maximumRows);
        long activationStarted = System.nanoTime();
        var activated = browser.writeJson("POST", runPath(organization, maximum.runId()) + "/activate", Map.of());
        long completed = System.nanoTime();
        assertThat(activated.statusCode()).as(activated.body()).isEqualTo(201);
        assertThat(tree(activated).path("outcome").path("recordCount").asInt()).isEqualTo(500);
        assertThat(tree(activated).path("outcome").path("createdCount").asInt()).isEqualTo(500);
        assertThat(count("product", organization)).isEqualTo(500);
        System.out.printf(Locale.ROOT,
                "DATA_IMPORT_CAPACITY database=postgres:18.6-alpine records=500 file_bytes=%d "
                        + "upload_mapping_validation_preview_confirmation_seconds=%.3f activation_seconds=%.3f%n",
                fileBytes, (activationStarted - preparationStarted) / 1_000_000_000.0,
                (completed - activationStarted) / 1_000_000_000.0);
    }

    private JsonNode previewProductCsv(Browser browser, UUID sourceId, byte[] csv, String filename) throws Exception {
        var uploaded = browser.uploadFilename(organization, sourceId, UUID.randomUUID(), csv, filename);
        assertThat(uploaded.statusCode()).as(uploaded.body()).isEqualTo(201);
        UUID runId = UUID.fromString(tree(uploaded).path("run").path("runId").asString());
        var columns = java.util.Arrays.stream(PRODUCT_HEADERS.split(","))
                .map(header -> Map.of("sourceColumn", header, "targetField", header, "ignored", false)).toList();
        var saved = browser.writeJson("POST", runPath(organization, runId) + "/mapping", Map.of(
                "columns", columns, "dateFormat", "NONE", "quantityFormat", "NONE"));
        assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);
        var validated = browser.writeJson("POST", runPath(organization, runId) + "/validation", Map.of());
        assertThat(validated.statusCode()).as(validated.body()).isEqualTo(200);
        var preview = browser.writeJson("POST", runPath(organization, runId) + "/preview", Map.of());
        assertThat(preview.statusCode()).as(preview.body()).isEqualTo(201);
        return tree(preview);
    }

    private PreparedRun prepareRun(Browser browser, UUID org, UUID sourceId, UUID storeId, String dataset,
            String headers, String rows) throws Exception {
        return prepareRun(browser, org, sourceId, storeId, dataset, headers, rows, null);
    }

    private PreparedRun prepareRun(Browser browser, UUID org, UUID sourceId, UUID storeId, String dataset,
            String headers, String rows, String storeCreationMode) throws Exception {
        var staged = stageRun(browser, org, sourceId, storeId, dataset, headers, rows);
        UUID runId = staged.runId();
        var validated = browser.writeJson("POST", runPath(org, runId) + "/validation", Map.of());
        assertThat(validated.statusCode()).as(validated.body()).isEqualTo(200);
        int blockingCount = tree(validated).path("blockingCount").asInt();
        String diagnostic = validated.body();
        if (blockingCount > 0) {
            diagnostic += " issues=" + browser.get(runPath(org, runId) + "/issues?validationRevision=1&limit=100").body();
        }
        assertThat(blockingCount).as(diagnostic).isZero();
        var previewRequest = new java.util.LinkedHashMap<String, Object>();
        if (storeCreationMode != null) previewRequest.put("storeCreationMode", storeCreationMode);
        var previewResponse = browser.writeJson("POST", runPath(org, runId) + "/preview", previewRequest);
        assertThat(previewResponse.statusCode()).as(previewResponse.body()).isEqualTo(201);
        String fingerprint = tree(previewResponse).path("previewSha256").asString();
        var confirmation = new java.util.LinkedHashMap<String, Object>();
        confirmation.put("previewSha256", fingerprint);
        confirmation.put("acknowledgeWarnings", true);
        if (storeCreationMode != null) confirmation.put("storeCreationMode", storeCreationMode);
        var confirmed = browser.writeJson("POST", runPath(org, runId) + "/preview/confirm", confirmation);
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        assertThat(tree(confirmed).path("status").asString()).isEqualTo("READY_TO_COMMIT");
        return staged;
    }

    private PreparedRun stageRun(Browser browser, UUID org, UUID sourceId, UUID storeId, String dataset,
            String headers, String rows) throws Exception {
        String csv = headers + "\r\n" + rows + "\r\n";
        var uploaded = browser.uploadDataset(org, sourceId, dataset, storeId, UUID.randomUUID(),
                csv.getBytes(StandardCharsets.UTF_8));
        assertThat(uploaded.statusCode()).as(uploaded.body()).isEqualTo(201);
        UUID runId = UUID.fromString(tree(uploaded).path("run").path("runId").asString());
        var columns = java.util.Arrays.stream(headers.split(","))
                .map(header -> Map.of("sourceColumn", header, "targetField", header, "ignored", false)).toList();
        var fields = java.util.List.of(headers.split(","));
        String dateFormat = fields.stream().anyMatch(java.util.Set.of("date_label", "as_of_date", "local_date")::contains)
                ? "ISO_8601" : "NONE";
        String quantityFormat = fields.stream().anyMatch(java.util.Set.of("quantity", "sold_quantity")::contains)
                ? "INTEGER_EA" : "NONE";
        var saved = browser.writeJson("POST", runPath(org, runId) + "/mapping", Map.of(
                "columns", columns, "dateFormat", dateFormat, "quantityFormat", quantityFormat));
        assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);
        return new PreparedRun(runId, sourceId);
    }

    private HttpResponse<String> uploadAfterBarrier(Browser browser, UUID sourceId, String csrf,
            CountDownLatch ready, CountDownLatch start) throws Exception {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Upload barrier timed out");
        return browser.sendCsv(organization, sourceId, UUID.randomUUID(), VALID_CSV, csrf, true);
    }

    private HttpResponse<String> activateAfterBarrier(Browser browser, UUID runId, CountDownLatch ready,
            CountDownLatch start) throws Exception {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Concurrent cutover start was not released");
        return browser.writeJson("POST", runPath(organization, runId) + "/activate", Map.of());
    }

    @Test
    void uploadChecksAuthorizationAndActualBytesEvenWithoutContentLength() throws Exception {
        var anonymous = new Browser();
        assertProblem(anonymous.get(sourcesPath(organization)), 401, "AUTH_REQUIRED");

        var adminBrowser = admin.browser();
        var sourceId = registerSource(adminBrowser, organization);
        var analystBrowser = analyst.browser();
        assertProblem(analystBrowser.upload(organization, sourceId, UUID.randomUUID(), VALID_CSV, true),
                403, "ACCESS_DENIED");
        var noCsrf = adminBrowser.sendCsv(organization, sourceId, UUID.randomUUID(), VALID_CSV, null, true);
        assertProblem(noCsrf, 403, "CSRF_INVALID");
        assertProblem(adminBrowser.uploadFilename(organization, sourceId, UUID.randomUUID(), VALID_CSV, "../private.csv"),
                400, "INVALID_REQUEST");
        assertProblem(adminBrowser.uploadWithContentType(organization, sourceId, UUID.randomUUID(), VALID_CSV,
                "text/csv; charset=ISO-8859-1"), 422, "IMPORT_INVALID_CSV");
        assertProblem(adminBrowser.upload(organization, sourceId, UUID.randomUUID(),
                new byte[] {(byte) 0xc3, 0x28}, false), 422, "IMPORT_INVALID_CSV");

        byte[] exactlyAtLimit = uploadAtLimit();
        assertThat(exactlyAtLimit).hasSize(TEST_UPLOAD_LIMIT);
        var accepted = adminBrowser.upload(organization, sourceId, UUID.randomUUID(), exactlyAtLimit, false);
        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(201);

        byte[] overLimit = java.util.Arrays.copyOf(exactlyAtLimit, TEST_UPLOAD_LIMIT + 1);
        var rejected = adminBrowser.upload(organization, sourceId, UUID.randomUUID(), overLimit, false);
        assertProblem(rejected, 413, "REQUEST_TOO_LARGE");
        assertThat(count("data_import_run", organization)).isEqualTo(1);
        assertThat(count("data_import_file", organization)).isEqualTo(1);
    }

    private static byte[] uploadAtLimit() {
        var csv = new StringBuilder(TEST_UPLOAD_LIMIT).append("externalId\r\n");
        while (csv.length() < TEST_UPLOAD_LIMIT) {
            int remaining = TEST_UPLOAD_LIMIT - csv.length();
            int fieldLength = Math.min(com.stockrescue.dataimports.application.CsvImportParser.MAX_FIELD_CODE_POINTS,
                    remaining - 2);
            csv.append("x".repeat(fieldLength)).append("\r\n");
        }
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String capacityProductRows(int count) {
        var rows = new StringBuilder(count * 160);
        for (int index = 1; index <= count; index++) {
            if (!rows.isEmpty()) rows.append("\r\n");
            rows.append(String.format(Locale.ROOT,
                    "CAP-%04d,Capacity item %04d,EA,BEST_BEFORE,CHILLED,DAIRY,REFRIGERATION_REQUIRED,SUPPLIER_DOCUMENT,capacity-evidence-%04d,Capacity measurement fixture",
                    index, index, index));
        }
        return rows.toString();
    }

    private UUID registerSource(Browser browser, UUID org) throws Exception {
        var response = browser.writeJson("POST", sourcesPath(org), Map.of(
                "sourceKey", "fixture-source", "kind", "SPREADSHEET", "displayName", "Synthetic CSV fixture"));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return UUID.fromString(tree(response).path("id").asString());
    }

    private UUID registerSource(Browser browser, UUID org, UUID store, String sourceKey) throws Exception {
        var response = browser.writeJson("POST", sourcesPath(org), Map.of("sourceKey", sourceKey,
                "kind", "SPREADSHEET", "displayName", "Synthetic cutover source", "storeId", store));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return UUID.fromString(tree(response).path("id").asString());
    }

    private PreparedOpeningRun prepareOpeningRun(Browser browser, UUID org, UUID sourceId, UUID storeId,
            OffsetDateTime cutoverAt, String documentReference, String rows) throws Exception {
        String headers = "store,sku,lot,storage_location,quantity,as_of_date,source_reference";
        var staged = stageRun(browser, org, sourceId, storeId, "OPENING_STOCK", headers, rows);
        var validation = browser.writeJson("POST", runPath(org, staged.runId()) + "/validation", Map.of());
        assertThat(validation.statusCode()).as(validation.body()).isEqualTo(200);
        assertThat(tree(validation).path("blockingCount").asInt()).as(validation.body()).isZero();
        var preview = browser.writeJson("POST", runPath(org, staged.runId()) + "/preview", Map.of(
                "openingCountEvidence", Map.of("sourceDocumentType", "PHYSICAL_COUNT",
                        "sourceDocumentReference", documentReference, "cutoverAt", cutoverAt.toString(),
                        "completePhysicalScope", true)));
        assertThat(preview.statusCode()).as(preview.body()).isEqualTo(201);
        String fingerprint = tree(preview).path("previewSha256").asString();
        var confirmation = browser.writeJson("POST", runPath(org, staged.runId()) + "/preview/confirm",
                Map.of("previewSha256", fingerprint, "acknowledgeWarnings", true));
        assertThat(confirmation.statusCode()).as(confirmation.body()).isEqualTo(200);
        assertThat(tree(confirmation).path("status").asString()).isEqualTo("PREVIEWED");
        return new PreparedOpeningRun(staged.runId(), fingerprint);
    }

    private Map<String, Object> inventoryReceipt(UUID location, UUID product, UUID lot, long expectedVersion,
            String documentReference) {
        return Map.ofEntries(Map.entry("requestId", UUID.randomUUID()), Map.entry("expectedVersion", expectedVersion),
                Map.entry("locationId", location), Map.entry("productId", product), Map.entry("lotId", lot),
                Map.entry("quantity", 1), Map.entry("supplierKey", "opening-race-supplier"),
                Map.entry("documentType", "DELIVERY"), Map.entry("documentReference", documentReference),
                Map.entry("documentLineReference", "opening-race-line"),
                Map.entry("physicallyReceivedAt", OffsetDateTime.now(ZoneId.of("UTC")).minusSeconds(1).toInstant().toString()),
                Map.entry("reason", "Verify inventory write serialization during opening cutover"),
                Map.entry("evidenceReference", "delivery:opening-race"));
    }

    private String salesHistoryPath(UUID org, UUID storeId, String kind) {
        return "/api/v1/organizations/" + org + "/stores/" + storeId + "/sales-history/" + kind;
    }

    private Map<String, Long> inventoryCounts() {
        return Map.of("positions", count("stock_position", organization), "movements", count("stock_movement", organization),
                "movementLines", count("stock_movement_line", organization), "receipts", count("goods_receipt", organization),
                "receiptLines", count("goods_receipt_line", organization), "allocations", count("stock_allocation", organization));
    }

    private User account() { return new User(); }

    private UUID user() {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO stockrescue.user_account(id,email_display) VALUES (:id,:email)")
                .param("id", id).param("email", id + "@example.test").update();
        jdbc.sql("INSERT INTO stockrescue.credential(user_id,password_hash) VALUES (:id,:hash)")
                .param("id", id).param("hash", passwordHash).update();
        return id;
    }

    private UUID organization(UUID owner, String name) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO stockrescue.organization(id,name,created_by_user_id) VALUES (:id,:name,:owner)")
                .param("id", id).param("name", name + " " + id).param("owner", owner).update();
        return id;
    }

    private UUID membership(UUID org, UUID user, String role) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO stockrescue.membership(id,org_id,user_id,org_role) VALUES (:id,:org,:user,:role)")
                .param("id", id).param("org", org).param("user", user).param("role", role).update();
        return id;
    }

    private UUID membershipId(UUID org, UUID user) {
        return jdbc.sql("SELECT id FROM stockrescue.membership WHERE org_id=:org AND user_id=:user")
                .param("org", org).param("user", user).query(UUID.class).single();
    }

    private UUID store(UUID org, String code) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO stockrescue.store(id,org_id,code,name,zone_id) VALUES (:id,:org,:code,:name,'UTC')")
                .param("id", id).param("org", org).param("code", code).param("name", "Import store " + code).update();
        return id;
    }

    private long count(String table, UUID org) {
        return jdbc.sql("SELECT count(*) FROM stockrescue." + table + " WHERE org_id=:org")
                .param("org", org).query(Long.class).single();
    }

    private String sourcesPath(UUID org) { return "/api/v1/organizations/" + org + "/data-imports/sources"; }
    private String runPath(UUID org, UUID run) { return "/api/v1/organizations/" + org + "/data-imports/runs/" + run; }
    private JsonNode tree(HttpResponse<String> response) throws Exception { return json.readTree(response.body()); }
    private static java.util.List<String> runIds(JsonNode page) {
        var ids = new java.util.ArrayList<String>();
        page.path("items").forEach(item -> ids.add(item.path("runId").asString()));
        return ids;
    }

    private void assertProblem(HttpResponse<String> response, int status, String code) throws Exception {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(tree(response).path("code").asString()).isEqualTo(code);
    }

    private final class Browser {
        private final HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();

        private Browser() { }

        private Browser(UUID userId) throws Exception {
            var response = writeJson("POST", "/api/v1/auth/sign-in",
                    Map.of("email", userId + "@example.test", "password", PASSWORD));
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        }

        private HttpResponse<String> get(String path) throws Exception { return send("GET", path, null, null, null); }

        private HttpResponse<String> writeJson(String method, String path, Object body) throws Exception {
            String token = tree(get("/api/v1/auth/csrf")).path("token").asString();
            return send(method, path, json.writeValueAsBytes(body), token, "application/json");
        }

        private HttpResponse<String> upload(UUID org, UUID source, UUID requestId, byte[] body, boolean knownLength) throws Exception {
            String token = tree(get("/api/v1/auth/csrf")).path("token").asString();
            return sendCsv(org, source, requestId, body, token, knownLength);
        }

        private HttpResponse<String> uploadDataset(UUID org, UUID source, String dataset, UUID storeId,
                UUID requestId, byte[] body) throws Exception {
            String token = tree(get("/api/v1/auth/csrf")).path("token").asString();
            String path = "/api/v1/organizations/" + org + "/data-imports/uploads?sourceId=" + source
                    + "&dataset=" + dataset + (storeId == null ? "" : "&storeId=" + storeId)
                    + "&filename=" + dataset.toLowerCase(java.util.Locale.ROOT) + ".csv&delimiter=COMMA";
            return send("POST", path, body, token, "text/csv", requestId);
        }

        private HttpResponse<String> uploadFilename(UUID org, UUID source, UUID requestId, byte[] body, String filename)
                throws Exception {
            String token = tree(get("/api/v1/auth/csrf")).path("token").asString();
            return sendCsv(org, source, requestId, body, token, true, filename, "text/csv");
        }

        private HttpResponse<String> uploadWithContentType(UUID org, UUID source, UUID requestId, byte[] body,
                String contentType) throws Exception {
            String token = tree(get("/api/v1/auth/csrf")).path("token").asString();
            return sendCsv(org, source, requestId, body, token, true, "products.csv", contentType);
        }

        private HttpResponse<String> uploadStore(UUID org, UUID source, UUID storeId, UUID requestId, byte[] body) throws Exception {
            String token = tree(get("/api/v1/auth/csrf")).path("token").asString();
            String path = "/api/v1/organizations/" + org + "/data-imports/uploads?sourceId=" + source
                    + "&dataset=LOTS&storeId=" + storeId + "&filename=lots.csv&delimiter=COMMA";
            return send("POST", path, body, token, "text/csv", requestId);
        }

        private HttpResponse<String> sendCsv(UUID org, UUID source, UUID requestId, byte[] body, String csrf, boolean knownLength)
                throws Exception {
            return sendCsv(org, source, requestId, body, csrf, knownLength, "products.csv", "text/csv");
        }

        private HttpResponse<String> sendCsv(UUID org, UUID source, UUID requestId, byte[] body, String csrf, boolean knownLength,
                String filename, String contentType) throws Exception {
            String path = "/api/v1/organizations/" + org + "/data-imports/uploads?sourceId=" + source
                    + "&dataset=PRODUCTS&filename=" + java.net.URLEncoder.encode(filename, StandardCharsets.UTF_8)
                    + "&delimiter=COMMA";
            HttpRequest.BodyPublisher publisher = knownLength ? HttpRequest.BodyPublishers.ofByteArray(body)
                    : HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body));
            var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .timeout(Duration.ofSeconds(30)).header("Content-Type", contentType)
                    .header("Idempotency-Key", requestId.toString()).POST(publisher);
            if (csrf != null) builder.header("X-CSRF-TOKEN", csrf);
            return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        }

        private HttpResponse<String> send(String method, String path, byte[] body, String csrf, String contentType, UUID requestId)
                throws Exception {
            var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .timeout(Duration.ofSeconds(30)).header("Content-Type", contentType)
                    .header("Idempotency-Key", requestId.toString()).header("X-CSRF-TOKEN", csrf)
                    .method(method, HttpRequest.BodyPublishers.ofByteArray(body));
            return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        }

        private HttpResponse<String> send(String method, String path, byte[] body, String csrf, String contentType) throws Exception {
            var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .timeout(Duration.ofSeconds(30));
            if (contentType != null) builder.header("Content-Type", contentType);
            if (csrf != null) builder.header("X-CSRF-TOKEN", csrf);
            var publisher = body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body);
            return client.send(builder.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private final class User {
        private final UUID id;
        private Browser browser;

        private User() { id = user(); }
        private Browser browser() throws Exception {
            if (browser == null) browser = new Browser(id);
            return browser;
        }
    }

    private record PreparedRun(UUID runId, UUID sourceId) { }
    private record PreparedOpeningRun(UUID runId, String previewSha256) { }
    private record LotSafety(String identityState, String recallState, String damageState, String manufacturerIdentityKey) { }
}
