package com.stockrescue.dataimports.http;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import com.github.dockerjava.api.model.ExposedPort;
import com.stockrescue.StockRescueApplication;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class DataImportRestartTest {
    private static final String PASSWORD = "data-import-restart-test-passphrase";
    private static final byte[] CSV = "sku,name\r\nMILK-1,Fresh milk\r\n".getBytes(StandardCharsets.UTF_8);
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void uploadedSourceAndStagingRemainInspectableAfterBackendAndDatabaseRestart() throws Exception {
        try (var database = new PostgreSQLContainer(DockerImageName.parse("postgres:18.6-alpine"))
                .withDatabaseName("stockrescue_test").withUsername("test_admin").withPassword("test-admin-password")
                .withInitScript("db/test-role.sql")) {
            database.start();
            UUID actor = UUID.randomUUID();
            UUID organization = UUID.randomUUID();
            UUID runId;
            var email = actor + "@example.test";
            var browser = new Browser();

            try (var application = application(database.getJdbcUrl())) {
                int port = ((WebServerApplicationContext) application).getWebServer().getPort();
                browser.port = port;
                var jdbc = application.getBean(JdbcClient.class);
                var encoder = application.getBean(PasswordEncoder.class);
                jdbc.sql("INSERT INTO stockrescue.user_account(id,email_display) VALUES (:id,:email)")
                        .param("id", actor).param("email", email).update();
                jdbc.sql("INSERT INTO stockrescue.credential(user_id,password_hash) VALUES (:id,:hash)")
                        .param("id", actor).param("hash", encoder.encode(PASSWORD)).update();
                jdbc.sql("INSERT INTO stockrescue.organization(id,name,created_by_user_id) VALUES (:id,'Import restart cooperative',:actor)")
                        .param("id", organization).param("actor", actor).update();
                jdbc.sql("INSERT INTO stockrescue.membership(id,org_id,user_id,org_role) VALUES (:id,:org,:actor,'ORG_ADMIN')")
                        .param("id", UUID.randomUUID()).param("org", organization).param("actor", actor).update();

                assertThat(browser.signIn(email).statusCode()).isEqualTo(200);
                var source = browser.writeJson("/api/v1/organizations/" + organization + "/data-imports/sources",
                        Map.of("sourceKey", "restart-fixture", "kind", "SPREADSHEET", "displayName", "Restart CSV fixture"));
                assertThat(source.statusCode()).as(source.body()).isEqualTo(201);
                UUID sourceId = UUID.fromString(browser.tree(source).path("id").asString());
                var upload = browser.upload(organization, sourceId, CSV);
                assertThat(upload.statusCode()).as(upload.body()).isEqualTo(201);
                runId = UUID.fromString(browser.tree(upload).path("run").path("runId").asString());
            }

            var docker = DockerClientFactory.instance().client();
            docker.restartContainerCmd(database.getContainerId()).withTimeout(10).exec();
            var binding = docker.inspectContainerCmd(database.getContainerId()).exec().getNetworkSettings().getPorts()
                    .getBindings().get(ExposedPort.tcp(5432))[0];
            var restartedUrl = "jdbc:postgresql://" + database.getHost() + ":" + binding.getHostPortSpec() + "/stockrescue_test";
            await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
                try (var connection = DriverManager.getConnection(restartedUrl, "stockrescue_app", "test-app-password")) {
                    assertThat(connection.isValid(1)).isTrue();
                } catch (java.sql.SQLException unavailable) {
                    throw new AssertionError("Import database reconnect failed: " + unavailable.getSQLState(), unavailable);
                }
            });

            try (var application = application(restartedUrl)) {
                browser.port = ((WebServerApplicationContext) application).getWebServer().getPort();
                assertThat(browser.signIn(email).statusCode()).isEqualTo(200);
                var inspected = browser.get("/api/v1/organizations/" + organization + "/data-imports/runs/" + runId);
                assertThat(inspected.statusCode()).as(inspected.body()).isEqualTo(200);
                assertThat(browser.tree(inspected).path("status").asString()).isEqualTo("SCANNED");
                assertThat(browser.tree(inspected).path("sourceRecordCount").asInt()).isEqualTo(1);
                assertThat(browser.tree(inspected).path("rows").get(0).path("values").path("sku").asString()).isEqualTo("MILK-1");
                var persistedBytes = application.getBean(JdbcClient.class).sql(
                        "SELECT content FROM stockrescue.data_import_file WHERE org_id=:org AND run_id=:run")
                        .param("org", organization).param("run", runId).query((row, index) -> row.getBytes("content")).single();
                assertThat(persistedBytes).containsExactly(CSV);
            }
        }
    }

    @Test
    void committedActivationAndOutboxSurviveBackendAndDatabaseRestartAndExactReplay() throws Exception {
        try (var database = new PostgreSQLContainer(DockerImageName.parse("postgres:18.6-alpine"))
                .withDatabaseName("stockrescue_test").withUsername("test_admin").withPassword("test-admin-password")
                .withInitScript("db/test-role.sql")) {
            database.start();
            UUID actor = UUID.randomUUID();
            UUID organization = UUID.randomUUID();
            UUID runId;
            Map<String, Object> activationIntent;
            var email = actor + "@example.test";
            var browser = new Browser();

            try (var application = application(database.getJdbcUrl())) {
                int port = ((WebServerApplicationContext) application).getWebServer().getPort();
                browser.port = port;
                var jdbc = application.getBean(JdbcClient.class);
                var encoder = application.getBean(PasswordEncoder.class);
                jdbc.sql("INSERT INTO stockrescue.user_account(id,email_display) VALUES (:id,:email)")
                        .param("id", actor).param("email", email).update();
                jdbc.sql("INSERT INTO stockrescue.credential(user_id,password_hash) VALUES (:id,:hash)")
                        .param("id", actor).param("hash", encoder.encode(PASSWORD)).update();
                jdbc.sql("INSERT INTO stockrescue.organization(id,name,created_by_user_id) VALUES (:id,'Import activation restart',:actor)")
                        .param("id", organization).param("actor", actor).update();
                jdbc.sql("INSERT INTO stockrescue.membership(id,org_id,user_id,org_role) VALUES (:id,:org,:actor,'ORG_ADMIN')")
                        .param("id", UUID.randomUUID()).param("org", organization).param("actor", actor).update();

                assertThat(browser.signIn(email).statusCode()).isEqualTo(200);
                var source = browser.writeJson("/api/v1/organizations/" + organization + "/data-imports/sources",
                        Map.of("sourceKey", "activation-restart-fixture", "kind", "SPREADSHEET", "displayName", "Activation restart fixture"));
                assertThat(source.statusCode()).as(source.body()).isEqualTo(201);
                UUID sourceId = UUID.fromString(browser.tree(source).path("id").asString());
                String headers = "sku,name,base_unit,date_marking_type,storage_category,category,classification_profile,"
                        + "classification_source_type,classification_evidence_reference,classification_reason";
                String row = "MILK-RESTART,Fresh milk,EA,BEST_BEFORE,CHILLED,DAIRY,REFRIGERATION_REQUIRED,"
                        + "SUPPLIER_DOCUMENT,package-label-restart,Reviewed package evidence";
                byte[] csv = (headers + "\r\n" + row + "\r\n").getBytes(StandardCharsets.UTF_8);
                var upload = browser.upload(organization, sourceId, csv);
                assertThat(upload.statusCode()).as(upload.body()).isEqualTo(201);
                runId = UUID.fromString(browser.tree(upload).path("run").path("runId").asString());
                String runPath = "/api/v1/organizations/" + organization + "/data-imports/runs/" + runId;
                var columns = java.util.Arrays.stream(headers.split(","))
                        .map(header -> Map.of("sourceColumn", header, "targetField", header, "ignored", false)).toList();
                var mapping = browser.writeJson(runPath + "/mapping", Map.of(
                        "columns", columns, "dateFormat", "NONE", "quantityFormat", "NONE"));
                assertThat(mapping.statusCode()).as(mapping.body()).isEqualTo(200);
                var validation = browser.writeJson(runPath + "/validation", Map.of());
                assertThat(validation.statusCode()).as(validation.body()).isEqualTo(200);
                assertThat(browser.tree(validation).path("blockingCount").asInt()).isZero();
                var preview = browser.writeJson(runPath + "/preview", Map.of());
                assertThat(preview.statusCode()).as(preview.body()).isEqualTo(201);
                var confirmation = browser.writeJson(runPath + "/preview/confirm", Map.of(
                        "previewSha256", browser.tree(preview).path("previewSha256").asString(),
                        "acknowledgeWarnings", true));
                assertThat(confirmation.statusCode()).as(confirmation.body()).isEqualTo(200);
                assertThat(browser.tree(confirmation).path("status").asString()).isEqualTo("READY_TO_COMMIT");

                var readyRun = browser.get(runPath);
                assertThat(readyRun.statusCode()).as(readyRun.body()).isEqualTo(200);
                var ready = browser.tree(readyRun);
                activationIntent = Map.of("manifestId", ready.path("previewManifestId").asString(),
                        "expectedPreviewSha256", ready.path("previewSha256").asString(),
                        "expectedRunVersion", ready.path("version").asLong());
                var activation = browser.writeJson(runPath + "/activate", activationIntent);
                assertThat(activation.statusCode()).as(activation.body()).isEqualTo(201);
                assertThat(browser.tree(activation).path("status").asString()).isEqualTo("COMMITTED");
                assertThat(browser.tree(activation).path("idempotentReplay").asBoolean()).isFalse();
                assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.product WHERE org_id=:org AND sku_normalized='MILK-RESTART'")
                        .param("org", organization).query(Long.class).single()).isEqualTo(1);
                assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_activation_outcome WHERE org_id=:org AND run_id=:run")
                        .param("org", organization).param("run", runId).query(Long.class).single()).isEqualTo(1);
                assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_outbox_event WHERE org_id=:org AND run_id=:run AND event_type='ImportActivated'")
                        .param("org", organization).param("run", runId).query(Long.class).single()).isEqualTo(1);
                assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.stock_movement WHERE org_id=:org")
                        .param("org", organization).query(Long.class).single()).isZero();
            }

            restartDatabase(database);
            String restartedUrl = jdbcUrl(database);
            try (var application = application(restartedUrl)) {
                browser.port = ((WebServerApplicationContext) application).getWebServer().getPort();
                assertThat(browser.signIn(email).statusCode()).isEqualTo(200);
                String runPath = "/api/v1/organizations/" + organization + "/data-imports/runs/" + runId;
                var status = browser.get(runPath);
                assertThat(status.statusCode()).as(status.body()).isEqualTo(200);
                assertThat(browser.tree(status).path("status").asString()).isEqualTo("COMMITTED");
                var delivery = browser.get(runPath + "/event-delivery");
                assertThat(delivery.statusCode()).as(delivery.body()).isEqualTo(200);
                assertThat(browser.tree(delivery).path("deliveryStatus").asString()).isIn("PENDING", "RETRYING");

                var replay = browser.writeJson(runPath + "/activate", activationIntent);
                assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
                assertThat(browser.tree(replay).path("status").asString()).isEqualTo("COMMITTED");
                assertThat(browser.tree(replay).path("idempotentReplay").asBoolean()).isTrue();
                var recovered = browser.get(runPath + "/activation-outcome");
                assertThat(recovered.statusCode()).as(recovered.body()).isEqualTo(200);
                assertThat(browser.tree(recovered).path("manifestId").asString()).isEqualTo(activationIntent.get("manifestId"));
                assertThat(browser.tree(recovered).path("idempotentReplay").asBoolean()).isFalse();
                var jdbc = application.getBean(JdbcClient.class);
                assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.product WHERE org_id=:org AND sku_normalized='MILK-RESTART'")
                        .param("org", organization).query(Long.class).single()).isEqualTo(1);
                assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_activation_outcome WHERE org_id=:org AND run_id=:run")
                        .param("org", organization).param("run", runId).query(Long.class).single()).isEqualTo(1);
                assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.data_import_outbox_event WHERE org_id=:org AND run_id=:run AND event_type='ImportActivated'")
                        .param("org", organization).param("run", runId).query(Long.class).single()).isEqualTo(1);
                assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.stock_movement WHERE org_id=:org")
                        .param("org", organization).query(Long.class).single()).isZero();
            }
        }
    }

    private ConfigurableApplicationContext application(String databaseUrl) {
        return new SpringApplicationBuilder(StockRescueApplication.class).profiles("local").run(
                "--server.port=0", "--spring.datasource.url=" + databaseUrl,
                "--spring.datasource.username=stockrescue_app", "--spring.datasource.password=test-app-password",
                "--spring.kafka.bootstrap-servers=127.0.0.1:1", "--stockrescue.intelligence.base-url=http://127.0.0.1:1",
                "--stockrescue.inventory.outbox-relay.enabled=false");
    }

    private void restartDatabase(PostgreSQLContainer database) throws Exception {
        var docker = DockerClientFactory.instance().client();
        docker.restartContainerCmd(database.getContainerId()).withTimeout(10).exec();
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            try (var connection = DriverManager.getConnection(jdbcUrl(database), "stockrescue_app", "test-app-password")) {
                assertThat(connection.isValid(1)).isTrue();
            } catch (java.sql.SQLException unavailable) {
                throw new AssertionError("Import database reconnect failed: " + unavailable.getSQLState(), unavailable);
            }
        });
    }

    private String jdbcUrl(PostgreSQLContainer database) {
        var binding = DockerClientFactory.instance().client().inspectContainerCmd(database.getContainerId()).exec()
                .getNetworkSettings().getPorts().getBindings().get(ExposedPort.tcp(5432))[0];
        return "jdbc:postgresql://" + database.getHost() + ":" + binding.getHostPortSpec() + "/stockrescue_test";
    }

    private final class Browser {
        private final HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        private int port;

        private HttpResponse<String> signIn(String email) throws Exception {
            String csrf = tree(get("/api/v1/auth/csrf")).path("token").asString();
            return send("POST", "/api/v1/auth/sign-in", json.writeValueAsBytes(Map.of("email", email, "password", PASSWORD)), csrf,
                    "application/json");
        }

        private HttpResponse<String> get(String path) throws Exception { return send("GET", path, null, null, null); }

        private HttpResponse<String> writeJson(String path, Object body) throws Exception {
            String csrf = tree(get("/api/v1/auth/csrf")).path("token").asString();
            return send("POST", path, json.writeValueAsBytes(body), csrf, "application/json");
        }

        private HttpResponse<String> upload(UUID org, UUID source, byte[] body) throws Exception {
            String csrf = tree(get("/api/v1/auth/csrf")).path("token").asString();
            String path = "/api/v1/organizations/" + org + "/data-imports/uploads?sourceId=" + source
                    + "&dataset=PRODUCTS&filename=products.csv&delimiter=COMMA";
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .timeout(Duration.ofSeconds(30)).header("Content-Type", "text/csv")
                    .header("Idempotency-Key", UUID.randomUUID().toString()).header("X-CSRF-TOKEN", csrf)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }

        private HttpResponse<String> send(String method, String path, byte[] body, String csrf, String contentType) throws Exception {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(30));
            if (contentType != null) request.header("Content-Type", contentType);
            if (csrf != null) request.header("X-CSRF-TOKEN", csrf);
            var publisher = body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body);
            return client.send(request.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString());
        }

        private JsonNode tree(HttpResponse<String> response) throws Exception { return json.readTree(response.body()); }
    }
}
