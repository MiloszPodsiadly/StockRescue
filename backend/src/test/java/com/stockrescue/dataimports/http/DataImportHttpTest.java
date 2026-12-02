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
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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
import com.stockrescue.dataimports.application.ImportRetentionService;
import com.stockrescue.dataimports.messaging.DataImportEventCodec;
import com.stockrescue.dataimports.persistence.DataImportOutboxRepository;
import com.stockrescue.inventory.application.InventoryReconciliationService;
import com.stockrescue.inventory.persistence.InventoryRepository;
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
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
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
    @Autowired private TestClock clock;
    @Autowired private JdbcClient jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private PasswordEncoder encoder;
    @Autowired private FoodSafetyProductClassificationConfirmationService classifications;
    @Autowired private ImportRetentionService importRetention;
    @Autowired private DataImportOutboxRepository dataImportOutbox;
    @Autowired private DataImportEventProcessor dataImportEvents;
    @Autowired private DataImportEventCodec dataImportEventCodec;
    @Autowired private InventoryOutboxRelay outboxRelay;
    @Autowired private InventoryMessagingMetrics messagingMetrics;
    @MockitoSpyBean private KafkaTemplate kafka;
    @MockitoSpyBean private ProductService products;
    @MockitoSpyBean private InventoryRepository inventoryRepository;
    @MockitoSpyBean private InventoryReconciliationService reconciliations;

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
        clock.set(Instant.now());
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

        var foreignRun = otherAdmin.browser().get(runPath(organization, runId));
        var unknownRun = otherAdmin.browser().get(runPath(organization, UUID.randomUUID()));
        assertProblem(foreignRun, 404, "RESOURCE_NOT_FOUND");
        assertProblem(unknownRun, 404, "RESOURCE_NOT_FOUND");
        assertThat(tree(foreignRun).path("detail").asString()).isEqualTo(tree(unknownRun).path("detail").asString());
        assertThat(tree(foreignRun).path("code").asString()).isEqualTo(tree(unknownRun).path("code").asString());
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
    void scopedRunCapabilitiesHideRawRowsAndRejectWritesForReadOnlyStoreMembers() throws Exception {
        var owner = admin.browser();
        UUID sourceId = registerSource(owner, organization, store, "read-only-run-source");
        String rawSentinel = "CONFIDENTIAL_RAW_CELL_7F3A";
        byte[] sourceCsv = new String(VALID_CSV, StandardCharsets.UTF_8).replace("MILK-1", rawSentinel)
                .getBytes(StandardCharsets.UTF_8);
        var uploaded = owner.uploadDataset(organization, sourceId, "DAILY_SALES", store, UUID.randomUUID(), sourceCsv);
        assertThat(uploaded.statusCode()).as(uploaded.body()).isEqualTo(201);
        UUID runId = UUID.fromString(tree(uploaded).path("run").path("runId").asString());
        UUID analystMembership = membershipId(organization, analyst.id);
        jdbc.sql("INSERT INTO stockrescue.store_grant(id,org_id,membership_id,store_id,role) VALUES (:id,:org,:membership,:store,'READ_ONLY_ANALYST')")
                .param("id", UUID.randomUUID()).param("org", organization).param("membership", analystMembership)
                .param("store", store).update();

        var analystBrowser = analyst.browser();
        var inspected = analystBrowser.get(runPath(organization, runId));
        assertThat(inspected.statusCode()).as(inspected.body()).isEqualTo(200);
        assertThat(tree(inspected).path("rows")).isEmpty();
        assertThat(inspected.body()).doesNotContain(rawSentinel);
        String actions = tree(inspected).path("allowedActions").toString();
        assertThat(actions).contains("READ_RUN");
        assertThat(actions).doesNotContain("READ_RAW_ROWS", "READ_ISSUES", "DOWNLOAD_ISSUE_REPORT",
                "READ_MAPPING", "READ_PREVIEW", "EDIT_MAPPING", "VALIDATE", "ABORT", "ACTIVATE", "APPROVE_CUTOVER");
        var directValidation = analystBrowser.writeJson("POST", runPath(organization, runId) + "/validation", Map.of());
        assertThat(directValidation.statusCode()).as(directValidation.body()).isEqualTo(403);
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
        assertThat(tree(template).path("maximumDatasetRecordCount").asInt()).isEqualTo(500);
        assertThat(tree(template).path("maximumColumnCount").asInt()).isEqualTo(100);
        assertThat(tree(template).path("fields").get(0).path("kind").asString()).isEqualTo("SKU");
        for (var field : tree(template).path("fields"))
            assertThat(field.path("maximumLength").asInt()).as(field.path("key").asString()).isPositive();
        assertThat(templateField(tree(template), "sku").path("maximumLength").asInt()).isEqualTo(64);
        var openingTemplate = browser.get("/api/v1/organizations/" + organization + "/data-imports/templates/OPENING_STOCK");
        assertThat(tree(openingTemplate).path("fields").get(3).path("key").asString()).isEqualTo("manufacturer_identity_key");
        assertThat(tree(openingTemplate).path("fields").get(3).path("required").asBoolean()).isFalse();
        assertThat(tree(openingTemplate).path("fields").get(5).path("kind").asString()).isEqualTo("QUANTITY_EA");
        assertThat(tree(openingTemplate).path("fields").get(6).path("kind").asString()).isEqualTo("DATE");
        assertThat(templateField(tree(openingTemplate), "source_reference").path("maximumLength").asInt()).isEqualTo(200);
        assertThat(tree(openingTemplate).path("maximumDatasetRecordCount").asInt()).isEqualTo(2_000);
        var salesTemplate = browser.get("/api/v1/organizations/" + organization + "/data-imports/templates/DAILY_SALES");
        assertThat(templateField(tree(salesTemplate), "source_reference").path("maximumLength").asInt()).isEqualTo(256);
        var availabilityTemplate = browser.get("/api/v1/organizations/" + organization + "/data-imports/templates/AVAILABILITY");
        assertThat(templateField(tree(availabilityTemplate), "source_reference").path("maximumLength").asInt()).isEqualTo(256);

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
        assertProblem(stale, 409, "IMPORT_STALE_PREVIEW");
        var unacknowledged = browser.writeJson("POST", runPath(organization, runId) + "/preview/confirm",
                Map.of("previewSha256", fingerprint, "acknowledgeWarnings", false));
        assertProblem(unacknowledged, 400, "INVALID_REQUEST");
        var confirmed = browser.writeJson("POST", runPath(organization, runId) + "/preview/confirm",
                Map.of("previewSha256", fingerprint, "acknowledgeWarnings", true));
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        assertThat(tree(confirmed).path("status").asString()).isEqualTo("READY_TO_COMMIT");
        var previousActivationIntent = activationIntent(browser, organization, runId);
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
        assertProblem(browser.get(issuePath), 409, "IMPORT_INVALID_TRANSITION");
        assertProblem(browser.get(runPath(organization, runId) + "/issues.csv?validationRevision=1&limit=10"),
                409, "IMPORT_INVALID_TRANSITION");
        var staleConfirmation = browser.writeJson("POST", runPath(organization, runId) + "/preview/confirm",
                Map.of("previewSha256", fingerprint, "acknowledgeWarnings", true));
        assertProblem(staleConfirmation, 409, "IMPORT_INVALID_TRANSITION");
        var revalidated = browser.writeJson("POST", runPath(organization, runId) + "/validation", Map.of());
        assertThat(revalidated.statusCode()).as(revalidated.body()).isEqualTo(200);
        assertThat(tree(revalidated).path("validationRevision").asInt()).isEqualTo(2);
        var currentIssues = browser.get(runPath(organization, runId) + "/issues?validationRevision=2&limit=10");
        assertThat(currentIssues.statusCode()).isEqualTo(200);
        assertThat(tree(currentIssues).path("warningCount").asInt()).isEqualTo(1);
        var replacementPreview = browser.writeJson("POST", runPath(organization, runId) + "/preview", Map.of());
        assertThat(replacementPreview.statusCode()).as(replacementPreview.body()).isEqualTo(201);
        var replacementDigest = tree(replacementPreview).path("previewSha256").asString();
        var replacementConfirmation = browser.writeJson("POST", runPath(organization, runId) + "/preview/confirm",
                Map.of("previewSha256", replacementDigest, "acknowledgeWarnings", true));
        assertThat(replacementConfirmation.statusCode()).as(replacementConfirmation.body()).isEqualTo(200);
        assertProblem(browser.writeJson("POST", runPath(organization, runId) + "/activate", previousActivationIntent),
                409, "IMPORT_STALE_PREVIEW");
        assertThat(count("product", organization)).isZero();
        var currentActivation = activate(browser, organization, runId);
        assertThat(currentActivation.statusCode()).as(currentActivation.body()).isEqualTo(201);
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
                400, "INVALID_REQUEST");
    }

    @Test
    void expiredImportRemainsReadableButCannotBeReportedAsSuccessfullyAborted() throws Exception {
        var owner = admin.browser();
        UUID sourceId = registerSource(owner, organization);
        var uploaded = owner.upload(organization, sourceId, UUID.randomUUID(), VALID_CSV, true);
        assertThat(uploaded.statusCode()).as(uploaded.body()).isEqualTo(201);
        UUID runId = UUID.fromString(tree(uploaded).path("run").path("runId").asString());

        importRetention.runCycle(clock.instant().plus(Duration.ofDays(31)));

        var abort = owner.writeJson("POST", runPath(organization, runId) + "/abort", Map.of());
        assertProblem(abort, 409, "IMPORT_RUN_EXPIRED");
        var savedRun = tree(owner.get(runPath(organization, runId)));
        assertThat(savedRun.path("status").asString()).isEqualTo("ABORTED");
        assertThat(savedRun.path("failureCode").asString()).isEqualTo("IMPORT_RUN_EXPIRED");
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
        assertProblem(preview, 409, "IMPORT_INVALID_TRANSITION");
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
    void datasetRowLimitsAreAdvertisedAndOversizeFilesAreRejectedBeforeStaging() throws Exception {
        var owner = admin.browser();
        var sourceId = registerSource(owner, organization);
        int initialRuns = (int) count("data_import_run", organization);
        int initialFiles = (int) count("data_import_file", organization);

        var ordinaryTemplate = owner.get("/api/v1/organizations/" + organization + "/data-imports/templates/PRODUCTS");
        assertThat(tree(ordinaryTemplate).path("maximumDatasetRecordCount").asInt()).isEqualTo(500);
        var ordinaryRows = new StringBuilder("sku\r\n");
        for (int row = 0; row < 500; row++) ordinaryRows.append("P").append(row).append("\r\n");
        var ordinaryAccepted = owner.uploadDataset(organization, sourceId, "PRODUCTS", null, UUID.randomUUID(),
                ordinaryRows.toString().getBytes(StandardCharsets.UTF_8));
        assertThat(ordinaryAccepted.statusCode()).as(ordinaryAccepted.body()).isEqualTo(201);

        var ordinaryOversize = new StringBuilder("sku\r\n");
        for (int row = 0; row < 501; row++) ordinaryOversize.append("P").append(row).append("\r\n");
        assertProblem(owner.uploadDataset(organization, sourceId, "PRODUCTS", null, UUID.randomUUID(),
                ordinaryOversize.toString().getBytes(StandardCharsets.UTF_8)), 422, "IMPORT_ACTIVATION_LIMIT");

        var openingSource = registerSource(owner, organization, store, "opening-capacity-boundary");
        var openingTemplate = owner.get("/api/v1/organizations/" + organization + "/data-imports/templates/OPENING_STOCK");
        assertThat(tree(openingTemplate).path("maximumDatasetRecordCount").asInt()).isEqualTo(2_000);
        var openingOversize = new StringBuilder("store,sku,lot,manufacturer_identity_key,storage_location,quantity,as_of_date,source_reference\r\n");
        for (int row = 0; row < 2_001; row++) {
            openingOversize.append("IMPORT-A,P0,L0,M0,L0000,0,2026-11-28,R").append(row).append("\r\n");
        }
        assertProblem(owner.uploadDataset(organization, openingSource, "OPENING_STOCK", store, UUID.randomUUID(),
                openingOversize.toString().getBytes(StandardCharsets.UTF_8)), 422, "IMPORT_ACTIVATION_LIMIT");
        assertThat(count("data_import_run", organization)).isEqualTo(initialRuns + 1);
        assertThat(count("data_import_file", organization)).isEqualTo(initialFiles + 1);
    }

    @Test
    void confirmedProductImportActivatesOnceWithCanonicalIdentityProvenanceAuditAndOutbox() throws Exception {
        var browser = admin.browser();
        var sourceId = registerSource(browser, organization);
        String productRow = "MILK-1,Milk,EA,BEST_BEFORE,CHILLED,DAIRY,REFRIGERATION_REQUIRED,SUPPLIER_DOCUMENT,package-label-1,Reviewed package evidence";
        var prepared = prepareRun(browser, organization, sourceId, null, "PRODUCTS", PRODUCT_HEADERS, productRow);

        var activationPath = runPath(organization, prepared.runId()) + "/activate";
        var intent = activationIntent(browser, organization, prepared.runId());
        assertProblem(browser.writeJson("POST", activationPath, Map.of()), 400, "INVALID_REQUEST");
        var malformedIntent = new java.util.LinkedHashMap<>(intent);
        malformedIntent.put("expectedPreviewSha256", "not-a-sha256");
        assertProblem(browser.writeJson("POST", activationPath, malformedIntent), 400, "INVALID_REQUEST");
        assertThat(count("product", organization)).isZero();
        var activated = browser.writeJson("POST", activationPath, intent);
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
        var changedIntent = new java.util.LinkedHashMap<>(intent);
        changedIntent.put("expectedRunVersion", ((Number) intent.get("expectedRunVersion")).longValue() + 1);
        assertProblem(browser.writeJson("POST", activationPath, changedIntent), 409, "IMPORT_CONFLICT");
        var exactReplay = browser.writeJson("POST", activationPath, intent);
        assertThat(exactReplay.statusCode()).as(exactReplay.body()).isEqualTo(200);
        assertThat(tree(exactReplay).path("idempotentReplay").asBoolean()).isTrue();
        var recoveredOutcome = browser.get(runPath(organization, prepared.runId()) + "/activation-outcome");
        assertThat(recoveredOutcome.statusCode()).isEqualTo(200);
        assertThat(tree(recoveredOutcome).path("idempotentReplay").asBoolean()).isFalse();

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

        var replay = browser.writeJson("POST", activationPath, intent);
        assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
        assertThat(tree(replay).path("idempotentReplay").asBoolean()).isTrue();
        assertThat(UUID.fromString(tree(replay).path("outcome").path("manifestId").asString())).isEqualTo(manifestId);
        assertThat(UUID.fromString(tree(replay).path("outcome").path("auditEntryId").asString())).isEqualTo(auditEntryId);
        assertThat(count("product", organization)).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_provenance p JOIN stockrescue.data_import_source_identity i ON i.org_id=p.org_id AND i.id=p.source_identity_id WHERE i.org_id=:org AND i.source_id=:source AND p.run_id=:run")
                .param("org", organization).param("source", sourceId).param("run", prepared.runId()).query(Long.class).single()).isEqualTo(1);

        var equivalentRun = prepareRun(browser, organization, sourceId, null, "PRODUCTS", PRODUCT_HEADERS, productRow);
        var equivalentActivation = activate(browser, organization, equivalentRun.runId());
        assertThat(equivalentActivation.statusCode()).as(equivalentActivation.body()).isEqualTo(200);
        assertThat(tree(equivalentActivation).path("status").asString()).isEqualTo("DUPLICATE");
        assertThat(tree(equivalentActivation).path("idempotentReplay").asBoolean()).isFalse();
        assertThat(tree(equivalentActivation).path("outcome").path("manifestId").asString()).isEqualTo(manifestId.toString());
        assertThat(tree(equivalentActivation).path("outcome").path("auditEntryId").asString()).isEqualTo(auditEntryId.toString());
        var duplicateRun = tree(browser.get(runPath(organization, equivalentRun.runId())));
        assertThat(duplicateRun.path("status").asString()).isEqualTo("DUPLICATE");
        assertThat(duplicateRun.path("duplicateOfRunId").asString()).isEqualTo(prepared.runId().toString());
        assertThat(jdbc.sql("""
                SELECT p.revision FROM stockrescue.data_import_provenance p
                JOIN stockrescue.data_import_source_identity i ON i.org_id=p.org_id AND i.id=p.source_identity_id
                WHERE i.org_id=:org AND i.source_id=:source AND i.external_id='MILK-1' ORDER BY p.revision
                """).param("org", organization).param("source", sourceId).query(Integer.class).list()).containsExactly(1);

        var changedIdentity = stageRun(browser, organization, sourceId, null, "PRODUCTS", PRODUCT_HEADERS,
                "MILK-1,Different milk,EA,BEST_BEFORE,CHILLED,DAIRY,REFRIGERATION_REQUIRED,SUPPLIER_DOCUMENT,package-label-1,Reviewed package evidence");
        var changedIdentityValidation = browser.writeJson("POST", runPath(organization, changedIdentity.runId()) + "/validation", Map.of());
        assertThat(tree(changedIdentityValidation).path("blockingCount").asInt()).isPositive();
        assertThat(browser.get(runPath(organization, changedIdentity.runId()) + "/issues?validationRevision=1&limit=10").body())
                .contains("PRODUCT_IDENTITY_CONFLICT");
        assertThat(count("product", organization)).isEqualTo(1);
    }

    @Test
    void equivalentImportsIgnoreFilenameRowOrderWhitespaceAndMappingRevisionButKeepScopeAndNewRows() throws Exception {
        var browser = admin.browser();
        var sourceId = registerSource(browser, organization);
        String firstRow = "SEMANTIC-A,Semantic bread A,EA,BEST_BEFORE,AMBIENT,BAKERY,PACKAGED_SHELF_STABLE_DRY_BAKERY,SUPPLIER_DOCUMENT,semantic-a,Reviewed package evidence";
        String secondRow = "SEMANTIC-B,Semantic bread B,EA,BEST_BEFORE,AMBIENT,BAKERY,PACKAGED_SHELF_STABLE_DRY_BAKERY,SUPPLIER_DOCUMENT,semantic-b,Reviewed package evidence";
        var original = prepareRun(browser, organization, sourceId, null, "PRODUCTS", PRODUCT_HEADERS,
                firstRow + "\r\n" + secondRow);
        var originalActivation = activate(browser, organization, original.runId());
        assertThat(originalActivation.statusCode()).as(originalActivation.body()).isEqualTo(201);
        assertThat(tree(originalActivation).path("status").asString()).isEqualTo("COMMITTED");
        byte[] originalRaw = jdbc.sql("SELECT raw_sha256 FROM stockrescue.data_import_file WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", original.runId()).query(byte[].class).single();

        var reorderedColumns = new java.util.ArrayList<>(java.util.Arrays.asList(PRODUCT_HEADERS.split(",")));
        java.util.Collections.reverse(reorderedColumns);
        String reorderedHeaders = String.join(",", reorderedColumns);
        String reorderedRows = java.util.stream.Stream.of(secondRow, firstRow)
                .map(row -> {
                    var fields = new java.util.ArrayList<>(java.util.Arrays.asList(row.split(",", -1)));
                    java.util.Collections.reverse(fields);
                    return fields.stream().map(value -> " " + value + " ").collect(java.util.stream.Collectors.joining(","));
                }).collect(java.util.stream.Collectors.joining("\r\n"));
        var equivalent = prepareRunWithOptions(browser, organization, sourceId, null, "PRODUCTS",
                reorderedHeaders, reorderedRows, null, "reformatted-equivalent.csv", true);
        var equivalentFile = jdbc.sql("SELECT original_filename,raw_sha256 FROM stockrescue.data_import_file WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", equivalent.runId())
                .query((row, index) -> Map.of("filename", row.getString("original_filename"), "raw", row.getBytes("raw_sha256"))).single();
        assertThat(equivalentFile.get("filename")).isEqualTo("reformatted-equivalent.csv");
        assertThat(java.security.MessageDigest.isEqual((byte[]) equivalentFile.get("raw"), originalRaw)).isFalse();
        assertThat(jdbc.sql("SELECT mapping_revision FROM stockrescue.data_import_run WHERE org_id=:org AND id=:run")
                .param("org", organization).param("run", equivalent.runId()).query(Integer.class).single()).isEqualTo(2);
        byte[] originalNormalized = jdbc.sql("SELECT normalized_sha256 FROM stockrescue.data_import_preview_manifest WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", original.runId()).query(byte[].class).single();
        byte[] equivalentNormalized = jdbc.sql("SELECT normalized_sha256 FROM stockrescue.data_import_preview_manifest WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", equivalent.runId()).query(byte[].class).single();
        assertThat(equivalentNormalized).containsExactly(originalNormalized);

        var originalIntent = activationIntent(browser, organization, equivalent.runId());
        var duplicateActivation = browser.writeJson("POST", runPath(organization, equivalent.runId()) + "/activate", originalIntent);
        assertThat(duplicateActivation.statusCode()).as(duplicateActivation.body()).isEqualTo(200);
        assertThat(tree(duplicateActivation).path("status").asString()).isEqualTo("DUPLICATE");
        assertThat(tree(duplicateActivation).path("idempotentReplay").asBoolean()).isFalse();
        assertThat(tree(duplicateActivation).path("outcome").path("manifestId").asString())
                .isEqualTo(tree(originalActivation).path("outcome").path("manifestId").asString());
        var duplicateRun = tree(browser.get(runPath(organization, equivalent.runId())));
        assertThat(duplicateRun.path("duplicateOfRunId").asString()).isEqualTo(original.runId().toString());
        assertThat(duplicateRun.path("allowedActions").toString()).contains("RECOVER_ACTIVATION_OUTCOME");
        assertThat(duplicateRun.path("allowedActions").toString()).doesNotContain("READ_EVENT_DELIVERY");
        var duplicateOutcome = browser.get(runPath(organization, equivalent.runId()) + "/activation-outcome");
        assertThat(duplicateOutcome.statusCode()).as(duplicateOutcome.body()).isEqualTo(200);
        assertThat(tree(duplicateOutcome).path("status").asString()).isEqualTo("DUPLICATE");
        assertThat(tree(duplicateOutcome).path("outcome").path("auditEntryId").asString())
                .isEqualTo(tree(originalActivation).path("outcome").path("auditEntryId").asString());
        var exactDuplicateReplay = browser.writeJson("POST", runPath(organization, equivalent.runId()) + "/activate", originalIntent);
        assertThat(exactDuplicateReplay.statusCode()).as(exactDuplicateReplay.body()).isEqualTo(200);
        assertThat(tree(exactDuplicateReplay).path("status").asString()).isEqualTo("DUPLICATE");
        assertThat(tree(exactDuplicateReplay).path("idempotentReplay").asBoolean()).isFalse();
        assertThat(count("product", organization)).isEqualTo(2);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_activation_outcome WHERE org_id=:org")
                .param("org", organization).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_semantic_activation WHERE org_id=:org")
                .param("org", organization).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_outbox_event WHERE org_id=:org AND event_type='ImportActivated'")
                .param("org", organization).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_provenance WHERE org_id=:org")
                .param("org", organization).query(Long.class).single()).isEqualTo(2);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org AND action='IMPORT_DUPLICATE_DETECTED' AND resource_id=:run")
                .param("org", organization).param("run", equivalent.runId()).query(Long.class).single()).isEqualTo(1);

        var otherSourceResponse = browser.writeJson("POST", sourcesPath(organization), Map.of(
                "sourceKey", "second-semantic-fixture-source", "kind", "SPREADSHEET",
                "displayName", "Second semantic source"));
        assertThat(otherSourceResponse.statusCode()).as(otherSourceResponse.body()).isEqualTo(201);
        UUID otherSource = UUID.fromString(tree(otherSourceResponse).path("id").asString());
        var separateScope = prepareRun(browser, organization, otherSource, null, "PRODUCTS", PRODUCT_HEADERS,
                firstRow + "\r\n" + secondRow);
        var separateActivation = activate(browser, organization, separateScope.runId());
        assertThat(separateActivation.statusCode()).as(separateActivation.body()).isEqualTo(201);
        assertThat(tree(separateActivation).path("status").asString()).isEqualTo("COMMITTED");

        var partialOverlap = prepareRun(browser, organization, sourceId, null, "PRODUCTS", PRODUCT_HEADERS,
                firstRow + "\r\nSEMANTIC-C,Semantic bread C,EA,BEST_BEFORE,AMBIENT,BAKERY,PACKAGED_SHELF_STABLE_DRY_BAKERY,SUPPLIER_DOCUMENT,semantic-c,Reviewed package evidence");
        var partialActivation = activate(browser, organization, partialOverlap.runId());
        assertThat(partialActivation.statusCode()).as(partialActivation.body()).isEqualTo(201);
        assertThat(tree(partialActivation).path("outcome").path("createdCount").asInt()).isEqualTo(1);
        assertThat(tree(partialActivation).path("outcome").path("reusedCount").asInt()).isEqualTo(1);
        assertThat(count("product", organization)).isEqualTo(3);
    }

    @Test
    void concurrentEquivalentRunsCommitOneBusinessActivationAndDurableDuplicateLink() throws Exception {
        var firstBrowser = admin.browser();
        var secondBrowser = new Browser(admin.id);
        var sourceId = registerSource(firstBrowser, organization);
        String row = "CONCURRENT-1,Concurrent bread,EA,BEST_BEFORE,AMBIENT,BAKERY,PACKAGED_SHELF_STABLE_DRY_BAKERY,SUPPLIER_DOCUMENT,concurrent-evidence,Reviewed package evidence";
        var firstRun = prepareRun(firstBrowser, organization, sourceId, null, "PRODUCTS", PRODUCT_HEADERS, row);
        var secondRun = prepareRun(secondBrowser, organization, sourceId, null, "PRODUCTS", PRODUCT_HEADERS, row);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        java.util.List<HttpResponse<String>> responses;
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> activateAfterBarrier(firstBrowser, firstRun.runId(), ready, start));
            var second = workers.submit(() -> activateAfterBarrier(secondBrowser, secondRun.runId(), ready, start));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            responses = java.util.List.of(first.get(45, TimeUnit.SECONDS), second.get(45, TimeUnit.SECONDS));
        } finally {
            start.countDown();
        }
        var winner = responses.stream().filter(response -> response.statusCode() == 201).findFirst().orElseThrow();
        var duplicate = responses.stream().filter(response -> response.statusCode() == 200).findFirst().orElseThrow();
        var winnerResult = tree(winner);
        var duplicateResult = tree(duplicate);
        assertThat(winnerResult.path("status").asString()).isEqualTo("COMMITTED");
        assertThat(duplicateResult.path("status").asString()).isEqualTo("DUPLICATE");
        assertThat(duplicateResult.path("idempotentReplay").asBoolean()).isFalse();
        UUID duplicateRunId = UUID.fromString(duplicateResult.path("runId").asString());
        UUID winnerRunId = UUID.fromString(winnerResult.path("runId").asString());
        assertThat(tree(firstBrowser.get(runPath(organization, duplicateRunId))).path("duplicateOfRunId").asString())
                .isEqualTo(winnerRunId.toString());
        assertThat(duplicateResult.path("outcome").path("manifestId").asString())
                .isEqualTo(winnerResult.path("outcome").path("manifestId").asString());
        assertThat(count("product", organization)).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_semantic_activation WHERE org_id=:org")
                .param("org", organization).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_activation_outcome WHERE org_id=:org")
                .param("org", organization).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_outbox_event WHERE org_id=:org AND event_type='ImportActivated'")
                .param("org", organization).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_provenance WHERE org_id=:org")
                .param("org", organization).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org AND action='IMPORT_ACTIVATED'")
                .param("org", organization).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org AND action='IMPORT_DUPLICATE_DETECTED'")
                .param("org", organization).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void productImportAcceptsAnUnmatchedValidGtinAndBlocksAnExistingMatchForOperatorReview() throws Exception {
        var browser = admin.browser();
        var sourceId = registerSource(browser, organization);
        String headers = PRODUCT_HEADERS + ",gtin";
        String row = "GTIN-MILK,Milk with barcode,EA,BEST_BEFORE,CHILLED,DAIRY,REFRIGERATION_REQUIRED,SUPPLIER_DOCUMENT,package-label-gtin,Reviewed package evidence,4006381333931";
        var prepared = prepareRun(browser, organization, sourceId, null, "PRODUCTS", headers, row);
        var activated = activate(browser, organization, prepared.runId());
        assertThat(activated.statusCode()).as(activated.body()).isEqualTo(201);
        assertThat(jdbc.sql("SELECT gtin FROM stockrescue.product WHERE org_id=:org AND sku_normalized='GTIN-MILK'")
                .param("org", organization).query(String.class).single()).isEqualTo("4006381333931");
        UUID canonicalProductId = jdbc.sql("SELECT id FROM stockrescue.product WHERE org_id=:org AND sku_normalized='GTIN-MILK'")
                .param("org", organization).query(UUID.class).single();

        var exactCsv = previewProductCsv(browser, sourceId,
                (headers + "\r\n" + row + "\r\n").getBytes(StandardCharsets.UTF_8), headers,
                "verified-catalog-reimport.csv");
        UUID exactRunId = UUID.fromString(exactCsv.path("runId").asString());
        assertThat(exactCsv.path("previewSha256").asString()).isNotBlank();
        var exactRow = jdbc.sql("SELECT plan_action,resolution->>'productId' AS product_id,(resolution->>'productVersion')::bigint AS product_version "
                        + "FROM stockrescue.data_import_preview_row WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", exactRunId)
                .query((result, index) -> Map.of("action", result.getString("plan_action"),
                        "productId", result.getString("product_id"), "productVersion", result.getLong("product_version"))).single();
        assertThat(exactRow.get("action")).isEqualTo("REUSE");
        assertThat(exactRow.get("productId")).isEqualTo(canonicalProductId.toString());
        assertThat(exactRow.get("productVersion")).isEqualTo(0L);
        assertThat(jdbc.sql("SELECT original_filename FROM stockrescue.data_import_file WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", exactRunId).query(String.class).single())
                .isEqualTo("verified-catalog-reimport.csv");
        var exactConfirmed = browser.writeJson("POST", runPath(organization, exactRunId) + "/preview/confirm",
                Map.of("previewSha256", exactCsv.path("previewSha256").asString(), "acknowledgeWarnings", true));
        assertThat(exactConfirmed.statusCode()).as(exactConfirmed.body()).isEqualTo(200);
        var exactIntent = activationIntent(browser, organization, exactRunId);
        var exactActivation = browser.writeJson("POST", runPath(organization, exactRunId) + "/activate", exactIntent);
        assertThat(exactActivation.statusCode()).as(exactActivation.body()).isEqualTo(200);
        assertThat(tree(exactActivation).path("status").asString()).isEqualTo("DUPLICATE");
        assertThat(tree(exactActivation).path("idempotentReplay").asBoolean()).isFalse();
        assertThat(tree(browser.get(runPath(organization, exactRunId))).path("duplicateOfRunId").asString())
                .isEqualTo(prepared.runId().toString());
        assertThat(jdbc.sql("SELECT id FROM stockrescue.product WHERE org_id=:org AND sku_normalized='GTIN-MILK'")
                .param("org", organization).query(UUID.class).single()).isEqualTo(canonicalProductId);
        assertThat(count("product", organization)).isEqualTo(1);
        var exactReplay = browser.writeJson("POST", runPath(organization, exactRunId) + "/activate", exactIntent);
        assertThat(exactReplay.statusCode()).as(exactReplay.body()).isEqualTo(200);
        assertThat(tree(exactReplay).path("status").asString()).isEqualTo("DUPLICATE");
        assertThat(tree(exactReplay).path("idempotentReplay").asBoolean()).isFalse();

        var duplicate = stageRun(browser, organization, sourceId, null, "PRODUCTS", headers,
                "GTIN-MILK-2,Other milk with same barcode,EA,BEST_BEFORE,CHILLED,DAIRY,REFRIGERATION_REQUIRED,SUPPLIER_DOCUMENT,package-label-gtin-2,Reviewed package evidence,4006381333931");
        var validation = browser.writeJson("POST", runPath(organization, duplicate.runId()) + "/validation", Map.of());
        assertThat(validation.statusCode()).as(validation.body()).isEqualTo(200);
        assertThat(tree(validation).path("blockingCount").asInt()).isPositive();
        assertThat(browser.get(runPath(organization, duplicate.runId()) + "/issues?validationRevision=1&limit=10").body())
                .contains("GTIN_REVIEW_REQUIRED");
        assertThat(count("product", organization)).isEqualTo(1);

        var changedGtin = stageRun(browser, organization, sourceId, null, "PRODUCTS", headers,
                row.replace("4006381333931", "036000291452"));
        var changedGtinValidation = browser.writeJson("POST", runPath(organization, changedGtin.runId()) + "/validation", Map.of());
        assertThat(tree(changedGtinValidation).path("blockingCount").asInt()).isPositive();
        assertThat(browser.get(runPath(organization, changedGtin.runId()) + "/issues?validationRevision=1&limit=10").body())
                .contains("PRODUCT_IDENTITY_CONFLICT");

        var archived = browser.writeJson("POST", "/api/v1/organizations/" + organization + "/products/" + canonicalProductId + "/archive",
                Map.of("requestId", UUID.randomUUID(), "expectedVersion", 0, "reason", "Retire the verified import fixture"));
        assertThat(archived.statusCode()).as(archived.body()).isEqualTo(200);
        var archivedImport = stageRun(browser, organization, sourceId, null, "PRODUCTS", headers, row);
        var archivedValidation = browser.writeJson("POST", runPath(organization, archivedImport.runId()) + "/validation", Map.of());
        assertThat(tree(archivedValidation).path("blockingCount").asInt()).isPositive();
        assertThat(browser.get(runPath(organization, archivedImport.runId()) + "/issues?validationRevision=1&limit=10").body())
                .contains("PRODUCT_ARCHIVED");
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

        var reviewedIntent = activationIntent(otherAdmin.browser(), organization, prepared.runId());
        assertProblem(browser.writeJson("POST", runPath(organization, prepared.runId()) + "/activate", reviewedIntent),
                403, "ACCESS_DENIED");
        assertThat(count("product", organization)).isZero();
        assertThat(jdbc.sql("SELECT status FROM stockrescue.data_import_run WHERE org_id=:org AND id=:run")
                .param("org", organization).param("run", prepared.runId()).query(String.class).single()).isEqualTo("READY_TO_COMMIT");
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_activation_outcome WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", prepared.runId()).query(Long.class).single()).isZero();
    }

    @Test
    void revokedOrganizationRoleCannotReplayOrReadACommittedImportOutcome() throws Exception {
        var browser = admin.browser();
        var sourceId = registerSource(browser, organization);
        var prepared = prepareRun(browser, organization, sourceId, null, "PRODUCTS", PRODUCT_HEADERS,
                "REPLAY-REVOKE-1,Committed before revocation,EA,BEST_BEFORE,CHILLED,DAIRY,REFRIGERATION_REQUIRED,SUPPLIER_DOCUMENT,evidence-1,Reviewed evidence");
        var acceptedIntent = activationIntent(browser, organization, prepared.runId());
        var activated = browser.writeJson("POST", runPath(organization, prepared.runId()) + "/activate", acceptedIntent);
        assertThat(activated.statusCode()).as(activated.body()).isEqualTo(201);

        membership(organization, otherAdmin.id, "ORG_ADMIN");
        var roleChange = otherAdmin.browser().writeJson("PATCH",
                "/api/v1/organizations/" + organization + "/members/" + membershipId(organization, admin.id) + "/role",
                Map.of("role", "MEMBER", "version", 0, "reason", "Revoke access to committed import outcome"));
        assertThat(roleChange.statusCode()).as(roleChange.body()).isEqualTo(200);

        assertProblem(browser.writeJson("POST", runPath(organization, prepared.runId()) + "/activate", acceptedIntent),
                403, "ACCESS_DENIED");
        assertProblem(browser.get(runPath(organization, prepared.runId()) + "/activation-outcome"),
                403, "ACCESS_DENIED");
        assertThat(count("product", organization)).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_activation_outcome WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", prepared.runId()).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_outbox_event WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", prepared.runId()).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void productArchivedAfterPreviewCannotBeReusedByActivation() throws Exception {
        var browser = admin.browser();
        var sourceId = registerSource(browser, organization);
        String row = "ARCHIVE-1,Archived product,EA,BEST_BEFORE,CHILLED,DAIRY,REFRIGERATION_REQUIRED,SUPPLIER_DOCUMENT,evidence-1,Reviewed evidence";
        var first = prepareRun(browser, organization, sourceId, null, "PRODUCTS", PRODUCT_HEADERS, row);
        assertThat(activate(browser, organization, first.runId()).statusCode())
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

        assertProblem(activate(browser, organization, reviewedReuse.runId()),
                409, "IMPORT_STALE_PREVIEW");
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

        var activated = activate(browser, organization, prepared.runId());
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
        var importedStore = activate(owner, organization, importedStoreRun.runId());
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
        String codeOnlyOpeningHeaders = "store,sku,lot,storage_location,quantity,as_of_date,source_reference";
        var changedEvidenceOpening = prepareOpeningRun(owner, organization, scopedSource, cutoverStore, cutoverAt,
                "cutover-count-safety-review", codeOnlyOpeningHeaders,
                "CUTOVER-STORE,CUTOVER-BAKERY,CUTOVER-LOT-01,A-01,100," + cutoverDate + ",count:safety-review");
        long safetyEvidenceVersion = jdbc.sql("SELECT version FROM stockrescue.manufacturer_lot WHERE org_id=:org AND id=:lot")
                .param("org", organization).param("lot", lot).query(Long.class).single();
        var revisedSafetyEvidence = owner.writeJson("POST", "/api/v1/organizations/" + organization + "/lots/" + lot
                + "/safety-status-evidence", Map.of("requestId", UUID.randomUUID(), "expectedVersion", safetyEvidenceVersion,
                        "reason", "Recheck supplier safety status during opening approval", "recallState", "UNKNOWN",
                        "damageState", "NOT_REPORTED", "provenance",
                        Map.of("source", "Supplier safety notice", "reference", "supplier:cutover-status-review-update")));
        assertThat(revisedSafetyEvidence.statusCode()).as(revisedSafetyEvidence.body()).isEqualTo(201);
        var changedSafetyApproval = approver.writeJson("POST",
                runPath(organization, changedEvidenceOpening.runId()) + "/cutover-approval",
                Map.of("previewSha256", changedEvidenceOpening.previewSha256(), "confirmed", true));
        assertProblem(changedSafetyApproval, 409, "IMPORT_CUTOVER_SAFETY_EVIDENCE_CHANGED");
        assertThat(owner.writeJson("POST", runPath(organization, changedEvidenceOpening.runId()) + "/abort", Map.of())
                .statusCode()).isEqualTo(200);
        safetyEvidenceVersion = jdbc.sql("SELECT version FROM stockrescue.manufacturer_lot WHERE org_id=:org AND id=:lot")
                .param("org", organization).param("lot", lot).query(Long.class).single();
        var restoredSafetyEvidence = owner.writeJson("POST", "/api/v1/organizations/" + organization + "/lots/" + lot
                + "/safety-status-evidence", Map.of("requestId", UUID.randomUUID(), "expectedVersion", safetyEvidenceVersion,
                        "reason", "Confirm current supplier safety status for physical opening", "recallState", "NOT_REPORTED",
                        "damageState", "NOT_REPORTED", "provenance",
                        Map.of("source", "Supplier safety notice", "reference", "supplier:cutover-status-restored")));
        assertThat(restoredSafetyEvidence.statusCode()).as(restoredSafetyEvidence.body()).isEqualTo(201);

        String exactOpeningHeaders = "store,sku,lot,manufacturer_identity_key,storage_location,quantity,as_of_date,source_reference";
        var duplicatePositions = stageRun(owner, organization, scopedSource, cutoverStore, "OPENING_STOCK",
                exactOpeningHeaders,
                "CUTOVER-STORE,CUTOVER-BAKERY,CUTOVER-LOT-01,registry:cutover-maker,A-01,100," + cutoverDate + ",count:position-a\r\n"
                        + "CUTOVER-STORE,CUTOVER-BAKERY,CUTOVER-LOT-01,,A-01,0," + cutoverDate + ",count:position-b");
        var duplicatePositionValidation = owner.writeJson("POST",
                runPath(organization, duplicatePositions.runId()) + "/validation", Map.of());
        assertThat(duplicatePositionValidation.statusCode()).as(duplicatePositionValidation.body()).isEqualTo(200);
        assertThat(tree(duplicatePositionValidation).path("blockingCount").asInt()).isEqualTo(2);
        var duplicatePositionIssues = owner.get(runPath(organization, duplicatePositions.runId())
                + "/issues?validationRevision=1&limit=10");
        assertThat(duplicatePositionIssues.body()).contains("DUPLICATE_LOGICAL_ROW");
        assertThat(duplicatePositionIssues.body()).doesNotContain("AMBIGUOUS_LOT_IDENTITY");
        var blockedDuplicatePreview = owner.writeJson("POST", runPath(organization, duplicatePositions.runId()) + "/preview",
                Map.of("openingCountEvidence", Map.of("sourceDocumentType", "PHYSICAL_COUNT",
                        "sourceDocumentReference", "duplicate-physical-position", "cutoverAt", cutoverAt.toString(),
                        "completePhysicalScope", true)));
        assertProblem(blockedDuplicatePreview, 409, "IMPORT_INVALID_TRANSITION");
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_cutover_approval WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", duplicatePositions.runId()).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_activation_outcome WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", duplicatePositions.runId()).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_outbox_event WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", duplicatePositions.runId()).query(Long.class).single()).isZero();
        assertThat(owner.writeJson("POST", runPath(organization, duplicatePositions.runId()) + "/abort", Map.of())
                .statusCode()).isEqualTo(200);

        var openingReferenceAtLimit = stageRun(owner, organization, scopedSource, cutoverStore, "OPENING_STOCK",
                exactOpeningHeaders,
                "CUTOVER-STORE,CUTOVER-BAKERY,CUTOVER-LOT-01,registry:cutover-maker,A-01,1," + cutoverDate + "," + "r".repeat(200));
        var openingReferenceAtLimitValidation = owner.writeJson("POST",
                runPath(organization, openingReferenceAtLimit.runId()) + "/validation", Map.of());
        assertThat(tree(openingReferenceAtLimitValidation).path("blockingCount").asInt()).isZero();
        assertThat(owner.writeJson("POST", runPath(organization, openingReferenceAtLimit.runId()) + "/abort", Map.of())
                .statusCode()).isEqualTo(200);
        var openingReferenceOverLimit = stageRun(owner, organization, scopedSource, cutoverStore, "OPENING_STOCK",
                exactOpeningHeaders,
                "CUTOVER-STORE,CUTOVER-BAKERY,CUTOVER-LOT-01,registry:cutover-maker,A-01,1," + cutoverDate + "," + "r".repeat(201));
        var openingReferenceOverLimitValidation = owner.writeJson("POST",
                runPath(organization, openingReferenceOverLimit.runId()) + "/validation", Map.of());
        assertThat(tree(openingReferenceOverLimitValidation).path("blockingCount").asInt()).isEqualTo(1);
        assertThat(owner.get(runPath(organization, openingReferenceOverLimit.runId())
                + "/issues?validationRevision=1&limit=10").body()).contains("source_reference", "FIELD_INVALID");
        assertThat(owner.writeJson("POST", runPath(organization, openingReferenceOverLimit.runId()) + "/abort", Map.of())
                .statusCode()).isEqualTo(200);

        String historyHeaders = "store,sku,local_date,sold_quantity,source_reference";
        String historyPrefix = "CUTOVER-STORE,CUTOVER-BAKERY," + cutoverDate.minusDays(1) + ",1,";
        var historyReferenceAtLimit = stageRun(owner, organization, scopedSource, cutoverStore, "DAILY_SALES",
                historyHeaders, historyPrefix + "h".repeat(256));
        var historyReferenceAtLimitValidation = owner.writeJson("POST",
                runPath(organization, historyReferenceAtLimit.runId()) + "/validation", Map.of());
        assertThat(tree(historyReferenceAtLimitValidation).path("blockingCount").asInt()).isZero();
        var historyReferenceOverLimit = stageRun(owner, organization, scopedSource, cutoverStore, "DAILY_SALES",
                historyHeaders, historyPrefix + "h".repeat(257));
        var historyReferenceOverLimitValidation = owner.writeJson("POST",
                runPath(organization, historyReferenceOverLimit.runId()) + "/validation", Map.of());
        assertThat(tree(historyReferenceOverLimitValidation).path("blockingCount").asInt()).isEqualTo(1);
        assertThat(owner.get(runPath(organization, historyReferenceOverLimit.runId())
                + "/issues?validationRevision=1&limit=10").body()).contains("source_reference", "FIELD_INVALID");

        var staleOpening = prepareOpeningRun(owner, organization, scopedSource, cutoverStore, cutoverAt,
                "stale-cutover-count", "CUTOVER-STORE,CUTOVER-BAKERY,CUTOVER-LOT-01,A-01,100," + cutoverDate + ",count:stale-row-1\r\n"
                        + "CUTOVER-STORE,CUTOVER-BAKERY,CUTOVER-LOT-01,A-02,0," + cutoverDate + ",count:stale-row-2");
        var staleApproval = approver.writeJson("POST",runPath(organization,staleOpening.runId())+"/cutover-approval",
                Map.of("previewSha256",staleOpening.previewSha256(),"confirmed",true));
        assertThat(staleApproval.statusCode()).as(staleApproval.body()).isEqualTo(200);

        var otherManufacturerLot = owner.writeJson("POST", "/api/v1/organizations/" + organization + "/lots", Map.of(
                "requestId", UUID.randomUUID(), "storeId", cutoverStore, "productId", product,
                "lotCode", "CUTOVER-LOT-01", "identityState", "CONFIRMED",
                "manufacturerIdentityKey", "registry:another-cutover-maker", "manufacturerVerified", true,
                "manufacturerProvenance", Map.of("source", "Manufacturer registry", "reference", "registry:another-cutover-maker"),
                "dateMarking", Map.of("labeledValue", "2027-12-31", "type", "BEST_BEFORE", "precision", "DAY",
                        "provenance", Map.of("source", "Original package", "reference", "package:other-cutover-date-label"))));
        assertThat(otherManufacturerLot.statusCode()).as(otherManufacturerLot.body()).isEqualTo(201);
        UUID otherLot = UUID.fromString(tree(otherManufacturerLot).path("id").asString());
        var otherLotSafety = owner.writeJson("POST", "/api/v1/organizations/" + organization + "/lots/" + otherLot
                + "/safety-status-evidence", Map.of("requestId", UUID.randomUUID(), "expectedVersion", 0,
                        "reason", "Review safety evidence for the second manufacturer lot",
                        "recallState", "NOT_REPORTED", "damageState", "NOT_REPORTED", "provenance",
                        Map.of("source", "Supplier safety notice", "reference", "supplier:other-cutover-lot")));
        assertThat(otherLotSafety.statusCode()).as(otherLotSafety.body()).isEqualTo(201);
        var staleActivation=activate(approver, organization, staleOpening.runId());
        assertProblem(staleActivation,409,"IMPORT_STALE_PREVIEW");
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.stock_movement WHERE org_id=:org AND store_id=:store")
                .param("org",organization).param("store",cutoverStore).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_activation_outcome WHERE org_id=:org AND run_id=:run")
                .param("org",organization).param("run",staleOpening.runId()).query(Long.class).single()).isZero();
        assertThat(owner.writeJson("POST",runPath(organization,staleOpening.runId())+"/abort",Map.of()).statusCode()).isEqualTo(200);

        var separateCanonicalPositions = stageRun(owner, organization, scopedSource, cutoverStore, "OPENING_STOCK",
                exactOpeningHeaders,
                "CUTOVER-STORE,CUTOVER-BAKERY,CUTOVER-LOT-01,registry:cutover-maker,A-01,1," + cutoverDate + ",count:lot-a\r\n"
                        + "CUTOVER-STORE,CUTOVER-BAKERY,CUTOVER-LOT-01,registry:another-cutover-maker,A-01,2," + cutoverDate + ",count:lot-b\r\n"
                        + "CUTOVER-STORE,CUTOVER-BAKERY,CUTOVER-LOT-01,registry:cutover-maker,A-02,3," + cutoverDate + ",count:location-b");
        var separateCanonicalValidation = owner.writeJson("POST",
                runPath(organization, separateCanonicalPositions.runId()) + "/validation", Map.of());
        assertThat(separateCanonicalValidation.statusCode()).as(separateCanonicalValidation.body()).isEqualTo(200);
        var separateCanonicalIssues = owner.get(runPath(organization, separateCanonicalPositions.runId())
                + "/issues?validationRevision=1&limit=10");
        assertThat(tree(separateCanonicalValidation).path("blockingCount").asInt())
                .as(separateCanonicalIssues.body()).isZero();
        assertThat(owner.writeJson("POST", runPath(organization, separateCanonicalPositions.runId()) + "/abort", Map.of())
                .statusCode()).isEqualTo(200);

        var ambiguousOpening = stageRun(owner, organization, scopedSource, cutoverStore, "OPENING_STOCK",
                codeOnlyOpeningHeaders, "CUTOVER-STORE,CUTOVER-BAKERY,CUTOVER-LOT-01,A-01,100," + cutoverDate + ",count:ambiguous");
        var ambiguousValidation = owner.writeJson("POST", runPath(organization, ambiguousOpening.runId()) + "/validation", Map.of());
        assertThat(ambiguousValidation.statusCode()).as(ambiguousValidation.body()).isEqualTo(200);
        assertThat(tree(ambiguousValidation).path("blockingCount").asInt()).isPositive();
        var ambiguousIssues = owner.get(runPath(organization, ambiguousOpening.runId()) + "/issues?validationRevision=1&limit=10");
        assertThat(ambiguousIssues.body()).contains("AMBIGUOUS_LOT_IDENTITY");
        assertThat(owner.writeJson("POST",runPath(organization,ambiguousOpening.runId())+"/abort",Map.of()).statusCode()).isEqualTo(200);
        var abortedActions = tree(owner.get(runPath(organization, ambiguousOpening.runId())))
                .path("allowedActions").toString();
        assertThat(abortedActions).contains("READ_ISSUES", "DOWNLOAD_ISSUE_REPORT");
        assertThat(owner.get(runPath(organization, ambiguousOpening.runId()) + "/issues?validationRevision=1&limit=10")
                .statusCode()).isEqualTo(200);
        assertThat(owner.get(runPath(organization, ambiguousOpening.runId())
                + "/issues.csv?validationRevision=1&limit=10").statusCode()).isEqualTo(200);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.stock_movement WHERE org_id=:org AND store_id=:store")
                .param("org", organization).param("store", cutoverStore).query(Long.class).single()).isZero();

        var opening = prepareOpeningRun(owner, organization, scopedSource, cutoverStore, cutoverAt,
                "cutover-count-2026-11", exactOpeningHeaders,
                "CUTOVER-STORE,CUTOVER-BAKERY,CUTOVER-LOT-01,registry:cutover-maker,A-01,100," + cutoverDate + ",count:row-1\r\n"
                        + "CUTOVER-STORE,CUTOVER-BAKERY,CUTOVER-LOT-01,registry:cutover-maker,A-02,0," + cutoverDate + ",count:row-2");
        var operatorRun = operator.browser().get(runPath(organization, opening.runId()));
        assertThat(operatorRun.statusCode()).as(operatorRun.body()).isEqualTo(200);
        String operatorActions = tree(operatorRun).path("allowedActions").toString();
        assertThat(operatorActions).contains("READ_RUN", "READ_RAW_ROWS", "READ_PREVIEW");
        assertThat(operatorActions).doesNotContain("APPROVE_CUTOVER", "ACTIVATE");
        var operatorActivation = activate(operator.browser(), organization, opening.runId());
        assertThat(operatorActivation.statusCode()).as(operatorActivation.body()).isEqualTo(403);
        UUID ownerMembership = membershipId(organization, admin.id);
        jdbc.sql("INSERT INTO stockrescue.store_grant(id,org_id,membership_id,store_id,role) VALUES (:id,:org,:membership,:store,'STORE_MANAGER')")
                .param("id", UUID.randomUUID()).param("org", organization).param("membership", ownerMembership)
                .param("store", cutoverStore).update();
        var ownerApproval = owner.writeJson("POST", runPath(organization, opening.runId()) + "/cutover-approval",
                Map.of("previewSha256", opening.previewSha256(), "confirmed", true));
        assertProblem(ownerApproval, 409, "IMPORT_CUTOVER_INDEPENDENT_APPROVER_REQUIRED");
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
        assertProblem(approver.writeJson("POST", runPath(organization, opening.runId()) + "/cutover-approval",
                Map.of("previewSha256", opening.previewSha256(), "confirmed", true)),
                409, "IMPORT_CUTOVER_ALREADY_ACTIVATED");
        var activated = tree(firstActivation);
        assertThat(activated.path("status").asString()).isEqualTo("RECONCILED");
        assertThat(activated.path("outcome").path("physicalUnits").asLong()).isEqualTo(100);
        assertThat(activated.path("outcome").path("reconciliationSeverity").asString()).isEqualTo("CLEAN");
        assertThat(jdbc.sql("SELECT p.on_hand FROM stockrescue.stock_position p JOIN stockrescue.storage_location l "
                + "ON l.org_id=p.org_id AND l.store_id=p.store_id AND l.id=p.location_id "
                + "WHERE p.org_id=:org AND p.store_id=:store ORDER BY l.code")
                .param("org", organization).param("store", cutoverStore).query(Long.class).list()).containsExactly(100L, 0L);
        assertThat(jdbc.sql("SELECT COALESCE(sum(on_hand),0) FROM stockrescue.stock_position WHERE org_id=:org AND store_id=:store AND lot_id=:lot")
                .param("org", organization).param("store", cutoverStore).param("lot", lot).query(Long.class).single()).isEqualTo(100L);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.stock_position WHERE org_id=:org AND store_id=:store AND lot_id=:lot")
                .param("org", organization).param("store", cutoverStore).param("lot", otherLot).query(Long.class).single()).isZero();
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
        UUID openingMovementId=UUID.fromString(activated.path("outcome").path("movementId").asString());
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.inventory_outbox_event WHERE org_id=:org AND store_id=:store AND movement_id=:movement")
                .param("org", organization).param("store", cutoverStore)
                .param("movement", openingMovementId)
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

        var replay = activate(approver, organization, opening.runId());
        assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
        assertThat(tree(replay).path("idempotentReplay").asBoolean()).isTrue();
        assertThat(jdbc.sql("SELECT sum(on_hand) FROM stockrescue.stock_position WHERE org_id=:org AND store_id=:store")
                .param("org", organization).param("store", cutoverStore).query(Long.class).single()).isEqualTo(100L);

        var history = prepareRun(owner, organization, scopedSource, cutoverStore, "DAILY_SALES",
                "store,sku,local_date,sold_quantity,source_reference",
                "CUTOVER-STORE,CUTOVER-BAKERY," + cutoverDate.minusDays(1) + ",340,sales:cutover-history");
        var historyActivation = activate(owner, organization, history.runId());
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
                "cutover-count-2026-11", exactOpeningHeaders,
                "CUTOVER-STORE,CUTOVER-BAKERY,CUTOVER-LOT-01,registry:cutover-maker,A-01,100," + cutoverDate + ",count:row-1\r\n"
                        + "CUTOVER-STORE,CUTOVER-BAKERY,CUTOVER-LOT-01,registry:cutover-maker,A-02,0," + cutoverDate + ",count:row-2");
        var secondApproval = approver.writeJson("POST", runPath(organization, secondOpening.runId()) + "/cutover-approval",
                Map.of("previewSha256", secondOpening.previewSha256(), "confirmed", true));
        assertThat(secondApproval.statusCode()).as(secondApproval.body()).isEqualTo(200);
        var competingManager = account();
        membership(organization, competingManager.id, "ORG_ADMIN");
        var competingManagerBrowser = competingManager.browser();
        long semanticClaimsBeforeRejectedAttempt = jdbc.sql(
                "SELECT count(*) FROM stockrescue.data_import_semantic_activation WHERE org_id=:org")
                .param("org", organization).query(Long.class).single();
        var unauthorizedActions = tree(competingManagerBrowser.get(runPath(organization, secondOpening.runId())))
                .path("allowedActions").toString();
        assertThat(unauthorizedActions).doesNotContain("ACTIVATE");
        assertProblem(activate(competingManagerBrowser, organization, secondOpening.runId()),
                409, "IMPORT_INVALID_TRANSITION");
        assertThat(jdbc.sql("SELECT status FROM stockrescue.data_import_run WHERE org_id=:org AND id=:run")
                .param("org", organization).param("run", secondOpening.runId()).query(String.class).single())
                .isEqualTo("READY_TO_COMMIT");
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_semantic_activation WHERE org_id=:org")
                .param("org", organization).query(Long.class).single()).isEqualTo(semanticClaimsBeforeRejectedAttempt);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org AND resource_id=:run AND action='IMPORT_DUPLICATE_DETECTED'")
                .param("org", organization).param("run", secondOpening.runId()).query(Long.class).single()).isZero();
        var duplicateOpening = activate(approver, organization, secondOpening.runId());
        assertThat(duplicateOpening.statusCode()).as(duplicateOpening.body()).isEqualTo(200);
        assertThat(tree(duplicateOpening).path("status").asString()).isEqualTo("DUPLICATE");
        var duplicateActions = tree(approver.get(runPath(organization, secondOpening.runId())))
                .path("allowedActions").toString();
        assertThat(duplicateActions).contains("READ_ISSUES", "DOWNLOAD_ISSUE_REPORT", "READ_MAPPING");
        assertThat(duplicateActions).doesNotContain("READ_PREVIEW");
        assertThat(approver.get(runPath(organization, secondOpening.runId()) + "/issues?validationRevision=1&limit=10")
                .statusCode()).isEqualTo(200);
        assertThat(approver.get(runPath(organization, secondOpening.runId())
                + "/issues.csv?validationRevision=1&limit=10").statusCode()).isEqualTo(200);
        assertProblem(approver.get(runPath(organization, secondOpening.runId())
                + "/preview?mappingRevision=1&validationRevision=1&limit=10"), 409, "IMPORT_INVALID_TRANSITION");
        assertThat(tree(approver.get(runPath(organization, secondOpening.runId())))
                .path("duplicateOfRunId").asString()).isEqualTo(opening.runId().toString());
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_activation_outcome WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", secondOpening.runId()).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT sum(on_hand) FROM stockrescue.stock_position WHERE org_id=:org AND store_id=:store")
                .param("org", organization).param("store", cutoverStore).query(Long.class).single()).isEqualTo(95L);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.stock_movement WHERE org_id=:org AND store_id=:store AND operation='OPENING_BALANCE'")
                .param("org", organization).param("store", cutoverStore).query(Long.class).single()).isEqualTo(1);

        var terminalPreviewRuns = java.util.List.of(opening.runId(), secondOpening.runId());
        var previewPayloadBefore = jdbc.sql("""
                SELECT count(*)::integer AS rows,count(resolution)::integer AS retained,
                    coalesce(sum(octet_length(resolution::text)),0)::bigint AS bytes
                FROM stockrescue.data_import_preview_row WHERE org_id=:org AND run_id IN (:runs)
                """).param("org", organization).param("runs", terminalPreviewRuns)
                .query((row, index) -> new PreviewPayloadStats(row.getInt("rows"), row.getInt("retained"),
                        row.getLong("bytes"))).single();
        assertThat(previewPayloadBefore.rows()).isPositive();
        assertThat(previewPayloadBefore.retained()).isEqualTo(previewPayloadBefore.rows());
        long previewUsageBefore = jdbc.sql("SELECT preview_bytes FROM stockrescue.data_import_storage_usage WHERE org_id=:org")
                .param("org", organization).query(Long.class).single();
        long evidenceUsageBefore = jdbc.sql("SELECT evidence_bytes FROM stockrescue.data_import_storage_usage WHERE org_id=:org")
                .param("org", organization).query(Long.class).single();
        Instant agedAt = Instant.now().minus(Duration.ofDays(366));
        ageTerminalPreviewRuns(organization, agedAt, terminalPreviewRuns);
        int purgedRows = importRetention.runCycle(agedAt.plus(Duration.ofDays(365)));
        assertThat(purgedRows).isEqualTo(previewPayloadBefore.rows());
        var previewPayloadAfter = jdbc.sql("""
                SELECT count(*)::integer AS rows,count(resolution)::integer AS retained,
                    coalesce(sum(octet_length(resolution::text)),0)::bigint AS bytes,
                    count(resolution_sha256)::integer AS proof_rows
                FROM stockrescue.data_import_preview_row WHERE org_id=:org AND run_id IN (:runs)
                """).param("org", organization).param("runs", terminalPreviewRuns)
                .query((row, index) -> new PreviewPayloadStats(row.getInt("rows"), row.getInt("retained"),
                        row.getLong("bytes"), row.getInt("proof_rows"))).single();
        assertThat(previewPayloadAfter.rows()).isEqualTo(previewPayloadBefore.rows());
        assertThat(previewPayloadAfter.retained()).isZero();
        assertThat(previewPayloadAfter.proofRows()).isEqualTo(previewPayloadBefore.rows());
        assertThat(jdbc.sql("SELECT preview_bytes FROM stockrescue.data_import_storage_usage WHERE org_id=:org")
                .param("org", organization).query(Long.class).single())
                .isEqualTo(previewUsageBefore - previewPayloadBefore.bytes());
        assertThat(jdbc.sql("SELECT evidence_bytes FROM stockrescue.data_import_storage_usage WHERE org_id=:org")
                .param("org", organization).query(Long.class).single()).isEqualTo(evidenceUsageBefore);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org "
                + "AND resource_type='data-import-preview-retention' AND action='IMPORT_PREVIEW_PAYLOAD_PURGED' "
                + "AND changes->>'rows'=:rows AND changes->>'payloadBytes'=:bytes")
                .param("org", organization).param("rows", Integer.toString(previewPayloadBefore.rows()))
                .param("bytes", Long.toString(previewPayloadBefore.bytes())).query(Long.class).single()).isEqualTo(1);

        var originalRecovery = owner.get(runPath(organization, opening.runId()) + "/activation-outcome");
        assertThat(originalRecovery.statusCode()).as(originalRecovery.body()).isEqualTo(200);
        assertThat(tree(originalRecovery).path("status").asString()).isEqualTo("RECONCILED");
        var duplicateRecovery = owner.get(runPath(organization, secondOpening.runId()) + "/activation-outcome");
        assertThat(duplicateRecovery.statusCode()).as(duplicateRecovery.body()).isEqualTo(200);
        assertThat(tree(duplicateRecovery).path("status").asString()).isEqualTo("DUPLICATE");

        var originalReplay = activate(approver, organization, opening.runId());
        assertThat(originalReplay.statusCode()).as(originalReplay.body()).isEqualTo(200);
        assertThat(tree(originalReplay).path("idempotentReplay").asBoolean()).isTrue();
        var duplicateRunView = tree(approver.get(runPath(organization, secondOpening.runId())));
        var duplicateReplayRequest = Map.of("manifestId", duplicateRunView.path("previewManifestId").asString(),
                "expectedPreviewSha256", duplicateRunView.path("previewSha256").asString(),
                "expectedRunVersion", duplicateRunView.path("version").asLong() - 1,
                "countManifestId", duplicateRunView.path("countManifestId").asString(),
                "approvalId", duplicateRunView.path("approvalId").asString());
        var duplicateReplay = approver.writeJson("POST", runPath(organization, secondOpening.runId()) + "/activate",
                duplicateReplayRequest);
        assertThat(duplicateReplay.statusCode()).as(duplicateReplay.body()).isEqualTo(200);
        assertThat(tree(duplicateReplay).path("status").asString()).isEqualTo("DUPLICATE");
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_outbox_event WHERE org_id=:org "
                + "AND run_id=:run AND event_type='ImportActivated'")
                .param("org", organization).param("run", opening.runId()).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_outbox_event WHERE org_id=:org "
                + "AND run_id=:run AND event_type='ImportActivated'")
                .param("org", organization).param("run", secondOpening.runId()).query(Long.class).single()).isZero();
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
            outboxRelay.dispatchOnce();
            assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.inventory_inbox i "
                    +"JOIN stockrescue.inventory_outbox_event e ON e.id=i.event_id "
                    +"WHERE e.org_id=:org AND e.store_id=:store AND e.movement_id=:movement")
                    .param("org",organization).param("store",cutoverStore).param("movement",openingMovementId)
                    .query(Long.class).single()).isEqualTo(2);
        });
    }

    @Test
    void fullStoreOpeningActivatesTwoThousandPositionsAtomicallyWithinMeasuredCapacity() throws Exception {
        var owner = admin.browser();
        var approver = otherAdmin.browser();
        membership(organization, otherAdmin.id, "ORG_ADMIN");
        var organizationSource = registerSource(owner, organization);
        var storeRun = prepareRun(owner, organization, organizationSource, null, "STORES",
                "external_store_id,code,name,timezone,address_line1,city,postal_code,country_code",
                "capacity-store-01,CAP,Capacity store,Europe/Warsaw,,,,", "IMPORT_ONBOARDING");
        var storeActivation = activate(owner, organization, storeRun.runId());
        assertThat(storeActivation.statusCode()).as(storeActivation.body()).isEqualTo(201);
        UUID capacityStore = jdbc.sql("SELECT id FROM stockrescue.store WHERE org_id=:org AND code_normalized='CAP'")
                .param("org", organization).query(UUID.class).single();

        var storePath = "/api/v1/organizations/" + organization + "/stores/" + capacityStore;
        var zoneResponse = owner.writeJson("POST", storePath + "/storage-zones",
                Map.of("name", "Ambient capacity storage", "temperatureClass", "AMBIENT"));
        assertThat(zoneResponse.statusCode()).as(zoneResponse.body()).isEqualTo(201);
        UUID zone = UUID.fromString(tree(zoneResponse).path("id").asString());
        int locationCount = 500;
        for (int index = 0; index < locationCount; index++) {
            String code = String.format(Locale.ROOT, "L%04d", index);
            jdbc.sql("INSERT INTO stockrescue.storage_location(id,org_id,store_id,zone_id,code,name) "
                            + "VALUES (:id,:org,:store,:zone,:code,:name)")
                    .param("id", UUID.randomUUID()).param("org", organization).param("store", capacityStore)
                    .param("zone", zone).param("code", code).param("name", "Synthetic shelf " + code).update();
        }

        var productIds = new java.util.ArrayList<String>();
        var lotRows = new java.util.ArrayList<CapacityLot>();
        for (int productIndex = 0; productIndex < 2; productIndex++) {
            String sku = "P" + productIndex;
            var productResponse = owner.writeJson("POST", "/api/v1/organizations/" + organization + "/products", Map.of(
                    "requestId", UUID.randomUUID(), "sku", sku, "name", "Capacity test product " + productIndex,
                    "baseUnit", "EA", "category", "BAKERY", "temperatureClass", "AMBIENT"));
            assertThat(productResponse.statusCode()).as(productResponse.body()).isEqualTo(201);
            UUID productId = UUID.fromString(tree(productResponse).path("id").asString());
            productIds.add(sku);
            var classification = owner.writeJson("POST", "/api/v1/organizations/" + organization + "/products/" + productId
                    + "/classification-evidence/operator-confirmations", Map.of(
                            "requestId", UUID.randomUUID(), "expectedProductVersion", 0, "category", "BAKERY",
                            "temperatureClass", "AMBIENT", "productProfile", "PACKAGED_SHELF_STABLE_DRY_BAKERY",
                            "sourceType", "ORIGINAL_PACKAGE", "evidenceReference", "package:capacity-" + productIndex,
                            "reason", "Reviewed synthetic product label for the cutover capacity fixture"));
            assertThat(classification.statusCode()).as(classification.body()).isEqualTo(201);
        }
        var policy = owner.writeJson("POST", "/api/v1/organizations/" + organization
                + "/food-safety-profiles/BAKERY/AMBIENT/versions", Map.of(
                        "requestId", UUID.randomUUID(), "expectedVersion", 0,
                        "reason", "Reviewed current bakery evidence for the synthetic capacity fixture",
                        "partialDateRule", "NO_NORMALIZATION", "reviewProvenance",
                        Map.of("source", "Reviewed food safety policy", "reference", "policy:capacity-fixture")));
        assertThat(policy.statusCode()).as(policy.body()).isEqualTo(201);

        for (int productIndex = 0; productIndex < productIds.size(); productIndex++) {
            String sku = productIds.get(productIndex);
            for (int lotIndex = 0; lotIndex < 2; lotIndex++) {
                String lotCode = "LOT-" + productIndex + "-" + lotIndex;
                String manufacturerKey = "M" + productIndex + "-" + lotIndex;
                var lotResponse = owner.writeJson("POST", "/api/v1/organizations/" + organization + "/lots", Map.of(
                        "requestId", UUID.randomUUID(), "storeId", capacityStore, "productId",
                        jdbc.sql("SELECT id FROM stockrescue.product WHERE org_id=:org AND sku_normalized=:sku")
                                .param("org", organization).param("sku", sku).query(UUID.class).single(),
                        "lotCode", lotCode, "identityState", "CONFIRMED", "manufacturerIdentityKey", manufacturerKey,
                        "manufacturerVerified", true, "manufacturerProvenance",
                        Map.of("source", "Manufacturer registry", "reference", manufacturerKey),
                        "dateMarking", Map.of("labeledValue", "2027-12-31", "type", "BEST_BEFORE", "precision", "DAY",
                                "provenance", Map.of("source", "Original package", "reference", "package:" + lotCode))));
                assertThat(lotResponse.statusCode()).as(lotResponse.body()).isEqualTo(201);
                UUID lotId = UUID.fromString(tree(lotResponse).path("id").asString());
                var statusEvidence = owner.writeJson("POST", "/api/v1/organizations/" + organization + "/lots/" + lotId
                        + "/safety-status-evidence", Map.of("requestId", UUID.randomUUID(), "expectedVersion", 0,
                                "reason", "Reviewed synthetic supplier safety status", "recallState", "NOT_REPORTED",
                                "damageState", "NOT_REPORTED", "provenance",
                                Map.of("source", "Supplier notice", "reference", "supplier:" + lotCode)));
                assertThat(statusEvidence.statusCode()).as(statusEvidence.body()).isEqualTo(201);
                lotRows.add(new CapacityLot(sku, lotCode, manufacturerKey));
            }
        }

        String headers = "store,sku,lot,manufacturer_identity_key,storage_location,quantity,as_of_date,source_reference";
        var cutoverAt = OffsetDateTime.now(ZoneId.of("Europe/Warsaw")).minusMinutes(1).withNano(0);
        String cutoverDate = cutoverAt.toLocalDate().toString();
        var rows = new StringBuilder(100_000);
        int record = 0;
        int physicalUnits = 0;
        for (int locationIndex = 0; locationIndex < locationCount; locationIndex++) {
            String locationCode = String.format(Locale.ROOT, "L%04d", locationIndex);
            for (CapacityLot lot : lotRows) {
                int quantity = record % 5 == 0 ? 0 : 1;
                physicalUnits += quantity;
                if (!rows.isEmpty()) rows.append("\r\n");
                rows.append("CAP,").append(lot.sku()).append(',').append(lot.lotCode()).append(',')
                        .append(lot.manufacturerKey()).append(',').append(locationCode).append(',').append(quantity)
                        .append(',').append(cutoverDate).append(",R").append(record++);
            }
        }
        assertThat(record).isEqualTo(2_000);
        int csvBytes = (headers.length() + 2 + rows.length() + 2);
        assertThat(csvBytes).isLessThan(TEST_UPLOAD_LIMIT);
        var scopedSource = registerSource(owner, organization, capacityStore, "full-store-capacity-source");
        long uploadMappingStarted = System.nanoTime();
        var staged = stageRun(owner, organization, scopedSource, capacityStore, "OPENING_STOCK", headers, rows.toString());
        long uploadMappingMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - uploadMappingStarted);

        long validationStarted = System.nanoTime();
        var validation = owner.writeJson("POST", runPath(organization, staged.runId()) + "/validation", Map.of());
        long validationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - validationStarted);
        assertThat(validation.statusCode()).as(validation.body()).isEqualTo(200);
        assertThat(tree(validation).path("blockingCount").asInt()).as(validation.body()).isZero();

        long previewStarted = System.nanoTime();
        var preview = owner.writeJson("POST", runPath(organization, staged.runId()) + "/preview", Map.of(
                "openingCountEvidence", Map.of("sourceDocumentType", "PHYSICAL_COUNT",
                        "sourceDocumentReference", "synthetic-full-store-2000",
                        "cutoverAt", cutoverAt.toString(), "completePhysicalScope", true)));
        long previewMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - previewStarted);
        assertThat(preview.statusCode()).as(preview.body()).isEqualTo(201);
        String previewSha256 = tree(preview).path("previewSha256").asString();
        var confirmed = owner.writeJson("POST", runPath(organization, staged.runId()) + "/preview/confirm",
                Map.of("previewSha256", previewSha256, "acknowledgeWarnings", true));
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        var approval = approver.writeJson("POST", runPath(organization, staged.runId()) + "/cutover-approval",
                Map.of("previewSha256", previewSha256, "confirmed", true));
        assertThat(approval.statusCode()).as(approval.body()).isEqualTo(200);
        System.out.printf(Locale.ROOT,
                "OPENING_CAPACITY_PRE_ACTIVATION positions=%d csv_bytes=%d upload_mapping_ms=%d validation_ms=%d preview_ms=%d%n",
                record, csvBytes, uploadMappingMillis, validationMillis, previewMillis);

        var failedOpeningWrites = new AtomicInteger();
        doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            if (failedOpeningWrites.incrementAndGet() == 1) {
                throw new com.stockrescue.inventory.domain.InventoryFailure(
                        com.stockrescue.inventory.domain.InventoryFailure.Kind.CONFLICT);
            }
            return result;
        }).when(inventoryRepository).postOpeningLines(
                org.mockito.ArgumentMatchers.any(UUID.class), org.mockito.ArgumentMatchers.any(UUID.class),
                org.mockito.ArgumentMatchers.any(UUID.class), org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.anyList());
        var failedActivation = activate(approver, organization, staged.runId());
        assertProblem(failedActivation, 409, "IMPORT_CONFLICT");
        assertThat(failedOpeningWrites.get()).isEqualTo(1);
        assertThat(countStore("stock_position", organization, capacityStore)).isZero();
        assertThat(countStore("stock_movement", organization, capacityStore)).isZero();
        assertThat(countStore("inventory_command_receipt", organization, capacityStore)).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_activation_outcome WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", staged.runId()).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_cutover_activation WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", staged.runId()).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_cutover_count_line WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", staged.runId()).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_outbox_event WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", staged.runId()).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT status FROM stockrescue.data_import_run WHERE org_id=:org AND id=:run")
                .param("org", organization).param("run", staged.runId()).query(String.class).single()).isEqualTo("READY_TO_COMMIT");
        org.mockito.Mockito.reset(inventoryRepository);

        var reconciliationNanos = new java.util.concurrent.atomic.AtomicLong();
        doAnswer(invocation -> {
            long started = System.nanoTime();
            try { return invocation.callRealMethod(); }
            finally { reconciliationNanos.set(System.nanoTime() - started); }
        }).when(reconciliations).reconcile(otherAdmin.id, organization, capacityStore);
        long activationStarted = System.nanoTime();
        var activated = activate(approver, organization, staged.runId());
        long activationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - activationStarted);
        assertThat(activated.statusCode()).as(activated.body()).isEqualTo(201);
        assertThat(tree(activated).path("status").asString()).isEqualTo("RECONCILED");
        assertThat(tree(activated).path("outcome").path("recordCount").asInt()).isEqualTo(2_000);
        assertThat(tree(activated).path("outcome").path("openingBalanceCount").asInt()).isEqualTo(2_000);
        assertThat(tree(activated).path("outcome").path("physicalUnits").asLong()).isEqualTo(physicalUnits);
        assertThat(tree(activated).path("outcome").path("reconciliationSeverity").asString()).isEqualTo("CLEAN");

        assertThat(countStore("stock_position", organization, capacityStore)).isEqualTo(2_000);
        assertThat(jdbc.sql("SELECT sum(on_hand) FROM stockrescue.stock_position WHERE org_id=:org AND store_id=:store")
                .param("org", organization).param("store", capacityStore).query(Long.class).single()).isEqualTo((long) physicalUnits);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.stock_movement_line l JOIN stockrescue.stock_movement m "
                        + "ON m.org_id=l.org_id AND m.store_id=l.store_id AND m.id=l.movement_id "
                        + "WHERE l.org_id=:org AND l.store_id=:store AND m.operation='OPENING_BALANCE'")
                .param("org", organization).param("store", capacityStore).query(Long.class).single()).isEqualTo(2_000L);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_cutover_count_line WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", staged.runId()).query(Long.class).single()).isEqualTo(2_000L);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.inventory_reconciliation_run WHERE org_id=:org AND store_id=:store "
                        + "AND checked_positions=2000 AND severity='CLEAN'")
                .param("org", organization).param("store", capacityStore).query(Long.class).single()).isEqualTo(1L);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_outbox_event WHERE org_id=:org AND run_id=:run")
                .param("org", organization).param("run", staged.runId()).query(Long.class).single()).isEqualTo(1L);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org AND resource_id=:run AND action='IMPORT_ACTIVATED'")
                .param("org", organization).param("run", staged.runId()).query(Long.class).single()).isEqualTo(1L);
        String pgVersion = jdbc.sql("SELECT current_setting('server_version')").query(String.class).single();
        String pgSharedBuffers = jdbc.sql("SELECT current_setting('shared_buffers')").query(String.class).single();
        System.out.printf(Locale.ROOT,
                "OPENING_CAPACITY positions=%d products=2 lots=4 locations=%d upload_mapping_ms=%d validation_ms=%d preview_ms=%d activation_with_reconciliation_ms=%d reconciliation_ms=%d java_processors=%d java_max_heap_bytes=%d os=%s postgres=%s postgres_shared_buffers=%s%n",
                2_000, locationCount, uploadMappingMillis, validationMillis, previewMillis, activationMillis,
                TimeUnit.NANOSECONDS.toMillis(reconciliationNanos.get()), Runtime.getRuntime().availableProcessors(),
                Runtime.getRuntime().maxMemory(), System.getProperty("os.name"), pgVersion, pgSharedBuffers);

        var largePreviewBefore = jdbc.sql("""
                SELECT count(*)::integer AS rows,count(resolution)::integer AS retained,
                    coalesce(sum(octet_length(resolution::text)),0)::bigint AS bytes
                FROM stockrescue.data_import_preview_row WHERE org_id=:org AND run_id=:run
                """).param("org", organization).param("run", staged.runId())
                .query((row, index) -> new PreviewPayloadStats(row.getInt("rows"), row.getInt("retained"),
                        row.getLong("bytes"))).single();
        assertThat(largePreviewBefore.rows()).isEqualTo(2_000);
        assertThat(largePreviewBefore.retained()).isEqualTo(2_000);
        long largePreviewUsage = jdbc.sql("SELECT preview_bytes FROM stockrescue.data_import_storage_usage WHERE org_id=:org")
                .param("org", organization).query(Long.class).single();
        long largeEvidenceUsage = jdbc.sql("SELECT evidence_bytes FROM stockrescue.data_import_storage_usage WHERE org_id=:org")
                .param("org", organization).query(Long.class).single();
        Instant agedAt = Instant.now().minus(Duration.ofDays(366));
        ageTerminalPreviewRuns(organization, agedAt, java.util.List.of(staged.runId()));
        assertThat(importRetention.runCycle(agedAt.plus(Duration.ofDays(365)))).isEqualTo(2_000);
        var largePreviewAfter = jdbc.sql("""
                SELECT count(*)::integer AS rows,count(resolution)::integer AS retained,
                    coalesce(sum(octet_length(resolution::text)),0)::bigint AS bytes,
                    count(resolution_sha256)::integer AS proof_rows
                FROM stockrescue.data_import_preview_row WHERE org_id=:org AND run_id=:run
                """).param("org", organization).param("run", staged.runId())
                .query((row, index) -> new PreviewPayloadStats(row.getInt("rows"), row.getInt("retained"),
                        row.getLong("bytes"), row.getInt("proof_rows"))).single();
        assertThat(largePreviewAfter.rows()).isEqualTo(2_000);
        assertThat(largePreviewAfter.retained()).isZero();
        assertThat(largePreviewAfter.proofRows()).isEqualTo(2_000);
        assertThat(jdbc.sql("SELECT preview_bytes FROM stockrescue.data_import_storage_usage WHERE org_id=:org")
                .param("org", organization).query(Long.class).single())
                .isEqualTo(largePreviewUsage - largePreviewBefore.bytes());
        assertThat(jdbc.sql("SELECT evidence_bytes FROM stockrescue.data_import_storage_usage WHERE org_id=:org")
                .param("org", organization).query(Long.class).single()).isEqualTo(largeEvidenceUsage);
    }

    @Test
    void lotImportDistinguishesTwoManufacturersThatUseTheSameLotCode() throws Exception {
        var owner=admin.browser();
        var catalogSource=registerSource(owner,organization);
        var productRun=prepareRun(owner,organization,catalogSource,null,"PRODUCTS",PRODUCT_HEADERS,
                "SHARED-LOT-BAKERY,Packaged product with manufacturer-specific lots,EA,BEST_BEFORE,AMBIENT,BAKERY,PACKAGED_SHELF_STABLE_DRY_BAKERY,ORIGINAL_PACKAGE,synthetic-product-sheet,Reviewed synthetic product evidence");
        assertThat(activate(owner, organization, productRun.runId()).statusCode()).isEqualTo(201);
        UUID productId=jdbc.sql("SELECT id FROM stockrescue.product WHERE org_id=:org AND sku_normalized='SHARED-LOT-BAKERY'")
                .param("org",organization).query(UUID.class).single();
        long productVersion=jdbc.sql("SELECT version FROM stockrescue.product WHERE org_id=:org AND id=:product")
                .param("org",organization).param("product",productId).query(Long.class).single();
        var classification=owner.writeJson("POST","/api/v1/organizations/"+organization+"/products/"+productId
                +"/classification-evidence/operator-confirmations",Map.of("requestId",UUID.randomUUID(),
                        "expectedProductVersion",productVersion,"category","BAKERY","temperatureClass","AMBIENT",
                        "productProfile","PACKAGED_SHELF_STABLE_DRY_BAKERY","sourceType","ORIGINAL_PACKAGE",
                        "evidenceReference","package:shared-lot-product-label","reason","Reviewed original package classification"));
        assertThat(classification.statusCode()).as(classification.body()).isEqualTo(201);
        UUID sourceId=registerSource(owner,organization,store,"shared-manufacturer-lot-source");
        String headers="sku,manufacturer_lot,date_label,date_precision,date_marking_type,provenance,identity_state,manufacturer_identity_key,manufacturer_source,manufacturer_reference,manufacturer_verified,date_source,date_reference,supplier_name,supplier_reference,source_evidence_reference";
        String rows="SHARED-LOT-BAKERY,LOT-SHARED-1,2027-04-30,DAY,USE_BY,Manufacturer A sheet,CONFIRMED,registry:maker-a,Manufacturer registry,registry:maker-a,true,Original package,date:lot-a,,,\r\n"
                +"SHARED-LOT-BAKERY,LOT-SHARED-1,2027-04-30,DAY,USE_BY,Manufacturer B sheet,CONFIRMED,registry:maker-b,Manufacturer registry,registry:maker-b,true,Original package,date:lot-b,,,";
        var lotRun=prepareRun(owner,organization,sourceId,store,"LOTS",headers,rows);
        var activated=activate(owner, organization, lotRun.runId());
        assertThat(activated.statusCode()).as(activated.body()).isEqualTo(201);
        assertThat(tree(activated).path("outcome").path("createdCount").asInt()).isEqualTo(2);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.manufacturer_lot WHERE org_id=:org AND product_id=:product AND lot_code='LOT-SHARED-1' AND identity_state='CONFIRMED'")
                .param("org",organization).param("product",productId).query(Long.class).single()).isEqualTo(2);
        assertThat(jdbc.sql("SELECT count(DISTINCT manufacturer_identity_key) FROM stockrescue.manufacturer_lot WHERE org_id=:org AND product_id=:product AND lot_code='LOT-SHARED-1'")
                .param("org",organization).param("product",productId).query(Long.class).single()).isEqualTo(2);
        assertThat(jdbc.sql("SELECT count(DISTINCT b.lot_id) FROM stockrescue.data_import_identity_binding b "
                +"JOIN stockrescue.data_import_source_identity i ON i.org_id=b.org_id AND i.id=b.source_identity_id "
                +"WHERE i.org_id=:org AND i.source_id=:source AND i.dataset_type='LOTS' AND b.entity_type='LOT'")
                .param("org",organization).param("source",sourceId).query(Long.class).single()).isEqualTo(2);
    }

    @Test
    void lotActivationUsesCurrentOperatorEvidenceAndRevokedStoreGrantBlocksAnotherRun() throws Exception {
        var owner = admin.browser();
        var catalogSource = registerSource(owner, organization);
        var importedProduct = prepareRun(owner, organization, catalogSource, null, "PRODUCTS", PRODUCT_HEADERS,
                "LOT-MILK,Milk for lots,EA,BEST_BEFORE,CHILLED,DAIRY,REFRIGERATION_REQUIRED,SUPPLIER_DOCUMENT,synthetic-product-sheet,Reviewed synthetic product evidence");
        assertThat(activate(owner, organization, importedProduct.runId()).statusCode())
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

        var activated = activate(lotOperator, organization, prepared.runId());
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
        var deniedIntent = activationIntent(admin.browser(), organization, deniedRun.runId());
        assertProblem(lotOperator.writeJson("POST", runPath(organization, deniedRun.runId()) + "/activate", deniedIntent),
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
        }).when(products).createForImport(any(UUID.class), any(UUID.class), any(UUID.class), any(ProductData.class),
                any(String.class), org.mockito.ArgumentMatchers.nullable(UUID.class),
                org.mockito.ArgumentMatchers.nullable(Long.class));

        var failed = activate(browser, organization, prepared.runId());
        assertProblem(failed, 409, "CATALOG_CONFLICT");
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
        assertThat(activate(browser, organization, productRun.runId()).statusCode())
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
        var firstActivation = activate(browser, organization, firstSalesRun.runId());
        assertThat(firstActivation.statusCode()).as(firstActivation.body()).isEqualTo(201);
        assertThat(tree(firstActivation).path("outcome").path("observationCount").asInt()).isEqualTo(1);
        assertThat(tree(firstActivation).path("outcome").path("createdCount").asInt()).isEqualTo(1);
        var firstActivationReplay = activate(browser, organization, firstSalesRun.runId());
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
        var replayActivation = activate(browser, organization, replaySourceRun.runId());
        assertThat(replayActivation.statusCode()).as(replayActivation.body()).isEqualTo(200);
        assertThat(tree(replayActivation).path("status").asString()).isEqualTo("DUPLICATE");
        assertThat(tree(replayActivation).path("idempotentReplay").asBoolean()).isFalse();
        assertThat(tree(browser.get(runPath(organization, replaySourceRun.runId())))
                .path("duplicateOfRunId").asString()).isEqualTo(firstSalesRun.runId().toString());
        UUID observationId = UUID.fromString(firstObservation.path("id").asString());
        UUID sourceIdentityId = UUID.fromString(firstObservation.path("sourceIdentityId").asString());
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.sales_history_revision WHERE org_id=:org AND observation_id=:id")
                .param("org", organization).param("id", observationId).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_provenance WHERE org_id=:org AND source_identity_id=:identity")
                .param("org", organization).param("identity", sourceIdentityId).query(Long.class).single()).isEqualTo(1);

        var lateRun = prepareRun(browser, organization, historySource, store, "DAILY_SALES", salesHeaders,
                "IMPORT-A,HISTORY-MILK,2026-03-27,3,daily-report-2026-03-27");
        assertThat(activate(browser, organization, lateRun.runId()).statusCode()).isEqualTo(201);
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
        assertThat(activate(browser, organization, availabilityRun.runId()).statusCode())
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
                409, "IMPORT_INVALID_TRANSITION");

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
    void historicalImportsRequireClosedStoreLocalDatesAndRejectTimezoneDrift() throws Exception {
        var browser = admin.browser();
        clock.set(Instant.parse("2026-03-29T00:30:00Z"));
        var catalogSource = registerSource(browser, organization);
        var productRun = prepareRun(browser, organization, catalogSource, null, "PRODUCTS", PRODUCT_HEADERS,
                "CLOSED-DATE-MILK,Closed date milk,EA,BEST_BEFORE,CHILLED,DAIRY,REFRIGERATION_REQUIRED,SUPPLIER_DOCUMENT,closed-date-label,Reviewed package evidence");
        assertThat(activate(browser, organization, productRun.runId()).statusCode()).isEqualTo(201);
        jdbc.sql("UPDATE stockrescue.store SET zone_id='Europe/Warsaw',version=version+1 WHERE org_id=:org AND id=:store")
                .param("org", organization).param("store", store).update();
        jdbc.sql("UPDATE stockrescue.store SET zone_id='America/Los_Angeles',version=version+1 WHERE org_id=:org AND id=:store")
                .param("org", organization).param("store", otherStore).update();

        var warsawSource = browser.writeJson("POST", sourcesPath(organization), Map.of(
                "sourceKey", "warsaw-history-" + UUID.randomUUID(), "kind", "SPREADSHEET",
                "displayName", "Warsaw closed-date history", "storeId", store));
        var losAngelesSource = browser.writeJson("POST", sourcesPath(organization), Map.of(
                "sourceKey", "los-angeles-history-" + UUID.randomUUID(), "kind", "SPREADSHEET",
                "displayName", "Los Angeles closed-date history", "storeId", otherStore));
        UUID warsawSourceId = UUID.fromString(tree(warsawSource).path("id").asString());
        UUID losAngelesSourceId = UUID.fromString(tree(losAngelesSource).path("id").asString());
        String headers = "store,sku,local_date,sold_quantity,source_reference";

        var warsawToday = stageRun(browser, organization, warsawSourceId, store, "DAILY_SALES", headers,
                "IMPORT-A,CLOSED-DATE-MILK,2026-03-29,1,warsaw-today");
        assertHistoricalDateBlocked(browser, warsawToday.runId());
        var warsawFuture = stageRun(browser, organization, warsawSourceId, store, "DAILY_SALES", headers,
                "IMPORT-A,CLOSED-DATE-MILK,2026-03-30,1,warsaw-future");
        assertHistoricalDateBlocked(browser, warsawFuture.runId());
        var availabilityToday = stageRun(browser, organization, warsawSourceId, store, "AVAILABILITY",
                "store,sku,local_date,in_stock_flag,source_reference",
                "IMPORT-A,CLOSED-DATE-MILK,2026-03-29,false,warsaw-availability-today");
        assertHistoricalDateBlocked(browser, availabilityToday.runId());
        var availabilityFuture = stageRun(browser, organization, warsawSourceId, store, "AVAILABILITY",
                "store,sku,local_date,in_stock_flag,source_reference",
                "IMPORT-A,CLOSED-DATE-MILK,2026-03-30,false,warsaw-availability-future");
        assertHistoricalDateBlocked(browser, availabilityFuture.runId());

        var closedWarsawDay = prepareRun(browser, organization, warsawSourceId, store, "DAILY_SALES", headers,
                "IMPORT-A,CLOSED-DATE-MILK,2026-03-28,1,warsaw-closed-day");
        assertThat(activate(browser, organization, closedWarsawDay.runId()).statusCode()).isEqualTo(201);

        var timezoneReviewed = prepareRun(browser, organization, warsawSourceId, store, "DAILY_SALES", headers,
                "IMPORT-A,CLOSED-DATE-MILK,2026-03-27,2,warsaw-reviewed-day");
        jdbc.sql("UPDATE stockrescue.store SET zone_id='America/Los_Angeles',version=version+1 WHERE org_id=:org AND id=:store")
                .param("org", organization).param("store", store).update();
        assertProblem(activate(browser, organization, timezoneReviewed.runId()), 409, "IMPORT_STALE_PREVIEW");
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.sales_history_observation WHERE org_id=:org AND created_by_run_id=:run")
                .param("org", organization).param("run", timezoneReviewed.runId()).query(Long.class).single()).isZero();

        var losAngelesToday = stageRun(browser, organization, losAngelesSourceId, otherStore, "DAILY_SALES", headers,
                "IMPORT-B,CLOSED-DATE-MILK,2026-03-28,1,los-angeles-today");
        assertHistoricalDateBlocked(browser, losAngelesToday.runId());
        var losAngelesFuture = stageRun(browser, organization, losAngelesSourceId, otherStore, "DAILY_SALES", headers,
                "IMPORT-B,CLOSED-DATE-MILK,2026-03-29,1,los-angeles-future");
        assertHistoricalDateBlocked(browser, losAngelesFuture.runId());

        var closedLosAngelesDay = prepareRun(browser, organization, losAngelesSourceId, otherStore, "DAILY_SALES", headers,
                "IMPORT-B,CLOSED-DATE-MILK,2026-03-27,1,los-angeles-closed-day");
        assertThat(activate(browser, organization, closedLosAngelesDay.runId()).statusCode()).isEqualTo(201);
    }

    private void assertHistoricalDateBlocked(Browser browser, UUID runId) throws Exception {
        var validation = browser.writeJson("POST", runPath(organization, runId) + "/validation", Map.of());
        assertThat(validation.statusCode()).as(validation.body()).isEqualTo(200);
        assertThat(tree(validation).path("blockingCount").asInt()).isPositive();
        var issues = browser.get(runPath(organization, runId) + "/issues?validationRevision=1&limit=20");
        assertThat(issues.body()).contains("HISTORY_DATE_NOT_CLOSED");
        assertProblem(browser.writeJson("POST", runPath(organization, runId) + "/preview", Map.of()),
                409, "IMPORT_INVALID_TRANSITION");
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
        var overLimit = browser.uploadDataset(organization, sourceId, "PRODUCTS", null, UUID.randomUUID(),
                (PRODUCT_HEADERS + "\r\n" + capacityProductRows(501) + "\r\n").getBytes(StandardCharsets.UTF_8));
        assertProblem(overLimit, 422, "IMPORT_ACTIVATION_LIMIT");
        assertThat(count("product", organization)).isZero();

        String maximumRows = capacityProductRows(500);
        int fileBytes = (PRODUCT_HEADERS + "\r\n" + maximumRows + "\r\n").getBytes(StandardCharsets.UTF_8).length;
        assertThat(fileBytes).isLessThan(TEST_UPLOAD_LIMIT);
        long preparationStarted = System.nanoTime();
        var maximum = prepareRun(browser, organization, sourceId, null, "PRODUCTS", PRODUCT_HEADERS, maximumRows);
        long activationStarted = System.nanoTime();
        var activated = activate(browser, organization, maximum.runId());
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
        return previewProductCsv(browser,sourceId,csv,PRODUCT_HEADERS,filename);
    }

    private JsonNode previewProductCsv(Browser browser,UUID sourceId,byte[] csv,String headers,String filename) throws Exception {
        var uploaded = browser.uploadFilename(organization, sourceId, UUID.randomUUID(), csv, filename);
        assertThat(uploaded.statusCode()).as(uploaded.body()).isEqualTo(201);
        UUID runId = UUID.fromString(tree(uploaded).path("run").path("runId").asString());
        var columns = java.util.Arrays.stream(headers.split(","))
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
        return prepareRunWithOptions(browser, org, sourceId, storeId, dataset, headers, rows, null, null, false);
    }

    private PreparedRun prepareRun(Browser browser, UUID org, UUID sourceId, UUID storeId, String dataset,
            String headers, String rows, String storeCreationMode) throws Exception {
        return prepareRunWithOptions(browser, org, sourceId, storeId, dataset, headers, rows,
                storeCreationMode, null, false);
    }

    private PreparedRun prepareRunWithOptions(Browser browser, UUID org, UUID sourceId, UUID storeId, String dataset,
            String headers, String rows, String storeCreationMode, String filename, boolean saveEquivalentMappingAgain)
            throws Exception {
        var staged = filename == null ? stageRun(browser, org, sourceId, storeId, dataset, headers, rows)
                : stageRun(browser, org, sourceId, storeId, dataset, headers, rows, filename);
        UUID runId = staged.runId();
        if (saveEquivalentMappingAgain) {
            var columns = java.util.Arrays.stream(headers.split(","))
                    .map(header -> Map.of("sourceColumn", header, "targetField", header, "ignored", false)).toList();
            var remapped = browser.writeJson("POST", runPath(org, runId) + "/mapping", Map.of(
                    "columns", columns, "dateFormat", "NONE", "quantityFormat", "NONE"));
            assertThat(remapped.statusCode()).as(remapped.body()).isEqualTo(200);
            assertThat(tree(remapped).path("mappingRevision").asInt()).isEqualTo(2);
        }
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
        return stageRun(browser, org, sourceId, storeId, dataset, headers, rows, null);
    }

    private PreparedRun stageRun(Browser browser, UUID org, UUID sourceId, UUID storeId, String dataset,
            String headers, String rows, String filename) throws Exception {
        String csv = headers + "\r\n" + rows + "\r\n";
        var uploaded = filename == null
                ? browser.uploadDataset(org, sourceId, dataset, storeId, UUID.randomUUID(), csv.getBytes(StandardCharsets.UTF_8))
                : browser.uploadFilename(org, sourceId, UUID.randomUUID(), csv.getBytes(StandardCharsets.UTF_8), filename);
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
        return activate(browser, organization, runId);
    }

    private HttpResponse<String> activate(Browser browser, UUID org, UUID runId) throws Exception {
        return browser.writeJson("POST", runPath(org, runId) + "/activate", activationIntent(browser, org, runId));
    }

    private Map<String, Object> activationIntent(Browser browser, UUID org, UUID runId) throws Exception {
        String path = runPath(org, runId);
        var runResponse = browser.get(path);
        assertThat(runResponse.statusCode()).as(runResponse.body()).isEqualTo(200);
        var run = tree(runResponse);
        var source = run;
        boolean committed = java.util.Set.of("COMMITTED", "RECONCILED").contains(run.path("status").asString());
        if (committed) {
            var outcomeResponse = browser.get(path + "/activation-outcome");
            assertThat(outcomeResponse.statusCode()).as(outcomeResponse.body()).isEqualTo(200);
            source = tree(outcomeResponse);
        }
        var intent = new java.util.LinkedHashMap<String, Object>();
        intent.put("manifestId", source.path(committed ? "manifestId" : "previewManifestId").asString());
        intent.put("expectedPreviewSha256", source.path("previewSha256").asString());
        intent.put("expectedRunVersion", source.path(committed ? "expectedRunVersion" : "version").asLong());
        var countManifestId = source.path("countManifestId");
        var approvalId = source.path("approvalId");
        if (!countManifestId.isMissingNode() && !countManifestId.isNull()
                && !approvalId.isMissingNode() && !approvalId.isNull()) {
            intent.put("countManifestId", countManifestId.asString());
            intent.put("approvalId", approvalId.asString());
        }
        return intent;
    }

    private static void ageTerminalPreviewRuns(UUID organization, Instant ageTo, java.util.List<UUID> runIds)
            throws Exception {
        try (var connection = java.sql.DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword())) {
            connection.setAutoCommit(false);
            try {
                try (var statement = connection.createStatement()) {
                    statement.execute("ALTER TABLE stockrescue.data_import_run DISABLE TRIGGER data_import_run_guard");
                    statement.execute("ALTER TABLE stockrescue.data_import_preview_manifest "
                            + "DISABLE TRIGGER data_import_preview_manifest_immutable");
                }
                try (var runUpdate = connection.prepareStatement("UPDATE stockrescue.data_import_run "
                        + "SET created_at=?,updated_at=? WHERE org_id=? AND id=? AND status IN ('RECONCILED','DUPLICATE')");
                     var manifestUpdate = connection.prepareStatement("UPDATE stockrescue.data_import_preview_manifest "
                        + "SET created_at=? WHERE org_id=? AND run_id=?")) {
                    var timestamp = ageTo.atOffset(ZoneOffset.UTC);
                    for (UUID runId : runIds) {
                        runUpdate.setObject(1, timestamp);
                        runUpdate.setObject(2, timestamp);
                        runUpdate.setObject(3, organization);
                        runUpdate.setObject(4, runId);
                        if (runUpdate.executeUpdate() != 1) throw new IllegalStateException("Terminal import run was not aged");
                        manifestUpdate.setObject(1, timestamp);
                        manifestUpdate.setObject(2, organization);
                        manifestUpdate.setObject(3, runId);
                        if (manifestUpdate.executeUpdate() < 1) throw new IllegalStateException("Preview manifest was not aged");
                    }
                }
                try (var statement = connection.createStatement()) {
                    statement.execute("SET CONSTRAINTS ALL IMMEDIATE");
                    statement.execute("ALTER TABLE stockrescue.data_import_run ENABLE TRIGGER data_import_run_guard");
                    statement.execute("ALTER TABLE stockrescue.data_import_preview_manifest "
                            + "ENABLE TRIGGER data_import_preview_manifest_immutable");
                }
                connection.commit();
            } catch (Exception failure) {
                connection.rollback();
                throw failure;
            }
        }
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
        return prepareOpeningRun(browser,org,sourceId,storeId,cutoverAt,documentReference,headers,rows);
    }

    private PreparedOpeningRun prepareOpeningRun(Browser browser, UUID org, UUID sourceId, UUID storeId,
            OffsetDateTime cutoverAt, String documentReference, String headers, String rows) throws Exception {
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

    private long countStore(String table, UUID org, UUID storeId) {
        return jdbc.sql("SELECT count(*) FROM stockrescue." + table + " WHERE org_id=:org AND store_id=:store")
                .param("org", org).param("store", storeId).query(Long.class).single();
    }

    private String sourcesPath(UUID org) { return "/api/v1/organizations/" + org + "/data-imports/sources"; }
    private String runPath(UUID org, UUID run) { return "/api/v1/organizations/" + org + "/data-imports/runs/" + run; }
    private JsonNode tree(HttpResponse<String> response) throws Exception { return json.readTree(response.body()); }

    private JsonNode templateField(JsonNode template, String key) {
        for (var field : template.path("fields")) {
            if (field.path("key").asString().equals(key)) return field;
        }
        throw new AssertionError("Import template field is missing: " + key);
    }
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

    @TestConfiguration
    static class ImportTimeConfiguration {
        @Bean @Primary TestClock importTestClock() { return new TestClock(); }
    }

    static final class TestClock extends java.time.Clock {
        private final AtomicReference<ClockReading> reading = new AtomicReference<>(new ClockReading(Instant.now(), System.nanoTime()));

        void set(Instant instant) { reading.set(new ClockReading(instant, System.nanoTime())); }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public java.time.Clock withZone(ZoneId zone) {
            TestClock source = this;
            return new java.time.Clock() {
                @Override public ZoneId getZone() { return zone; }
                @Override public java.time.Clock withZone(ZoneId next) { return source.withZone(next); }
                @Override public Instant instant() { return source.instant(); }
            };
        }
        @Override public Instant instant() {
            var current = reading.get();
            return current.instant().plusNanos(System.nanoTime() - current.nanoTime());
        }
    }

    private record ClockReading(Instant instant, long nanoTime) { }
    private record PreviewPayloadStats(int rows, int retained, long bytes, int proofRows) {
        private PreviewPayloadStats(int rows, int retained, long bytes) { this(rows, retained, bytes, 0); }
    }
    private record PreparedRun(UUID runId, UUID sourceId) { }
    private record CapacityLot(String sku, String lotCode, String manufacturerKey) { }
    private record PreparedOpeningRun(UUID runId, String previewSha256) { }
    private record LotSafety(String identityState, String recallState, String damageState, String manufacturerIdentityKey) { }
}
