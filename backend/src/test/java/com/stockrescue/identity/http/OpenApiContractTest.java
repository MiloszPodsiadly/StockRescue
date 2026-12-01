package com.stockrescue.identity.http;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import com.stockrescue.support.InfrastructureTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"local", "contract"})
class OpenApiContractTest extends InfrastructureTestBase {
    @LocalServerPort private int port;
    @Autowired private ObjectMapper json;

    @Test
    void reviewedContractMatchesBackendRoutesAndSchemas() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v3/api-docs.yaml"))
                .timeout(Duration.ofSeconds(30)).GET().build();
        var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        var contract = response.body().replace("\r\n", "\n");
        var path = Path.of("../contracts/http/openapi.yaml");
        if (Boolean.getBoolean("updateApiContract")) {
            Files.createDirectories(path.getParent());
            Files.writeString(path, contract, StandardCharsets.UTF_8);
        } else {
            assertThat(contract).isEqualTo(Files.readString(path, StandardCharsets.UTF_8).replace("\r\n", "\n"));
        }
        assertThat(contract).contains("/api/v1/auth/sign-in", "/api/v1/auth/sign-up", "X-CSRF-TOKEN", "SRSESSION")
                .contains("CsrfResponse:", "UserResponse:", "RegistrationResponse:", "Credentials:")
                .contains("/api/v1/organizations:", "/api/v1/organizations/{organizationId}:",
                        "/api/v1/auth/active-organization:", "/api/v1/auth/me/effective-permissions:", "OnboardingRequest:", "PermissionsResponse:")
                .doesNotContain("/api/health", "password_hash");
        var schemaRequest = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v3/api-docs")).GET().build();
        var document=json.readTree(HttpClient.newHttpClient().send(schemaRequest,HttpResponse.BodyHandlers.ofString()).body());
        var schemas=document.path("components").path("schemas");
        var dataImports = "/api/v1/organizations/{organizationId}/data-imports";
        assertThat(document.path("paths").path(dataImports + "/sources").path("post").path("operationId").asString())
                .isEqualTo("registerDataImportSource");
        assertThat(document.path("paths").path(dataImports + "/sources").path("get").path("operationId").asString())
                .isEqualTo("listDataImportSources");
        var upload = document.path("paths").path(dataImports + "/uploads").path("post");
        assertThat(upload.path("operationId").asString()).isEqualTo("uploadImportCsv");
        assertThat(upload.path("requestBody").path("content").has("text/csv")).isTrue();
        assertThat(upload.path("requestBody").path("content").path("text/csv").path("schema").path("format").asString())
                .isEqualTo("binary");
        assertThat(upload.path("parameters")).anyMatch(parameter -> parameter.path("name").asString().equals("Idempotency-Key"));
        for (var status : java.util.List.of("200", "201", "401", "403", "404", "409", "413", "422", "429"))
            assertThat(upload.path("responses").has(status)).as("CSV upload response %s is documented", status).isTrue();
        assertThat(upload.path("security").get(0).has("session")).isTrue();
        assertThat(document.path("paths").path(dataImports + "/runs/{runId}").path("get").path("operationId").asString())
                .isEqualTo("getDataImportRun");
        assertThat(document.path("paths").path(dataImports + "/templates/{dataset}").path("get").path("operationId").asString())
                .isEqualTo("getDataImportTemplate");
        assertThat(document.path("paths").path(dataImports + "/runs/{runId}/mapping").path("post").path("operationId").asString())
                .isEqualTo("saveDataImportMapping");
        assertThat(document.path("paths").path(dataImports + "/runs/{runId}/validation").path("post").path("operationId").asString())
                .isEqualTo("validateDataImportRun");
        assertThat(document.path("paths").path(dataImports + "/runs/{runId}/issues").path("get").path("operationId").asString())
                .isEqualTo("listDataImportIssues");
        assertThat(document.path("paths").path(dataImports + "/runs/{runId}/issues.csv").path("get").path("operationId").asString())
                .isEqualTo("exportDataImportIssueReport");
        assertThat(document.path("paths").path(dataImports + "/runs/{runId}/preview").path("post").path("operationId").asString())
                .isEqualTo("createDataImportPreview");
        assertThat(document.path("paths").path(dataImports + "/runs/{runId}/preview").path("get").path("operationId").asString())
                .isEqualTo("getDataImportPreview");
        assertThat(document.path("paths").path(dataImports + "/runs/{runId}/preview/confirm").path("post").path("operationId").asString())
                .isEqualTo("confirmDataImportPreview");
        var cutoverApproval = document.path("paths").path(dataImports + "/runs/{runId}/cutover-approval").path("post");
        assertThat(cutoverApproval.path("operationId").asString()).isEqualTo("approveOpeningCutover");
        assertThat(schemas.path("CutoverApprovalRequest").path("properties").has("previewSha256")).isTrue();
        assertThat(schemas.path("CutoverApprovalRequest").path("properties").has("confirmed")).isTrue();
        assertThat(schemas.path("CutoverApprovalView").path("properties").has("approvalId")).isTrue();
        assertThat(schemas.path("OpeningCountEvidence").path("properties").has("completePhysicalScope")).isTrue();
        assertThat(schemas.path("MappingRequest").path("properties").has("columns")).isTrue();
        var importFieldMaximum = schemas.path("TemplateFieldView").path("properties").path("maximumLength");
        assertThat(importFieldMaximum.path("type").asString()).isEqualTo("integer");
        assertThat(importFieldMaximum.path("minimum").asInt()).isEqualTo(1);
        assertThat(importFieldMaximum.path("description").asString()).contains("UTF-16 code units");
        assertThat(schemas.path("ValidationResult").path("properties").has("blockingCount")).isTrue();
        assertThat(schemas.path("PreviewView").path("properties").has("previewSha256")).isTrue();
        assertThat(schemas.path("ConfirmationView").path("properties").has("activationContractAvailable")).isFalse();
        var transferReceive=schemas.path("TransferReceiveRequest");
        assertThat(transferReceive.path("properties").has("physicallyReceivedAt")).isTrue();
        assertThat(transferReceive.path("required")).noneMatch(value->value.asString().equals("physicallyReceivedAt"));
        var policyPath="/api/v1/organizations/{organizationId}/food-safety-profiles/{productCategory}/{temperatureClass}/versions";
        assertThat(document.path("paths").path(policyPath).path("post").path("operationId").asString()).isEqualTo("recordFoodSafetyPolicyReview");
        assertThat(document.path("paths").path(policyPath).path("get").path("operationId").asString()).isEqualTo("listFoodSafetyPolicyVersions");
        var lotPath="/api/v1/organizations/{organizationId}/lots";
        assertThat(document.path("paths").path(lotPath).path("post").path("operationId").asString()).isEqualTo("registerManufacturerLot");
        var sourcePath=lotPath+"/{lotId}/source-evidence";
        var correctionPath=lotPath+"/{lotId}/corrections";
        var eligibilityPath=lotPath+"/{lotId}/eligibility";
        assertThat(document.path("paths").path(eligibilityPath).path("get").path("operationId").asString()).isEqualTo("evaluateLotEligibility");
        assertThat(document.path("paths").path(lotPath+"/{lotId}/safety-status-evidence").path("post").path("operationId").asString()).isEqualTo("recordLotSafetyEvidence");
        var decisions=schemas.path("EligibilityResponse").path("properties").path("decision").path("enum");
        assertThat(decisions).extracting(value -> value.asString()).containsExactly("ALLOWED","DENIED","REQUIRES_REVIEW");
        assertThat(schemas.path("EligibilityResponse").path("properties").path("policy").path("anyOf")).hasSize(2);
        assertThat(schemas.path("FoodSafetyPolicyHistoryResponse").path("properties").path("current").path("anyOf")).hasSize(2);
        var policyInput=schemas.path("RecordFoodSafetyPolicyReviewRequest").path("properties");
        assertThat(policyInput.has("approvalStatus")).isFalse();
        assertThat(policyInput.has("allowExpiredUseBy")).isFalse();
        assertThat(schemas.path("FoodSafetyPolicyVersionResponse").path("properties").path("reviewStatus").path("enum").toString())
                .isEqualTo("[\"RECORDED_UNVERIFIED\"]");
        var policyVersionPath=policyPath+"/{policyVersionId}";
        var approvalEvidencePath=policyVersionPath+"/approval-evidence";
        assertThat(document.path("paths").has(approvalEvidencePath)).isFalse();
        assertThat(schemas.has("SubmitPolicyApprovalEvidenceRequest")).isFalse();
        assertThat(schemas.has("ApprovalVerificationResponse")).isFalse();
        assertThat(document.path("paths").path(correctionPath).path("post").path("operationId").asString()).isEqualTo("correctLotMetadata");
        assertThat(document.path("paths").path(correctionPath).path("get").path("operationId").asString()).isEqualTo("listLotCorrections");
        for (var field:java.util.List.of("requestId","expectedVersion","reason","evidenceReviewed"))
            assertThat(schemas.path("CorrectLotMetadataRequest").path("required")).anyMatch(value -> value.asString().equals(field));
        for (var field:java.util.List.of("before","after","actorUserId","actorMembershipId","recordedAt","resultVersion"))
            assertThat(schemas.path("LotCorrectionResponse").path("properties").has(field)).isTrue();
        assertThat(document.path("paths").path(sourcePath).path("post").path("operationId").asString()).isEqualTo("registerSourceEvidence");
        assertThat(document.path("paths").path(sourcePath).path("get").path("operationId").asString()).isEqualTo("traceLotSources");
        assertThat(schemas.path("DateMarkingResponse").path("properties").path("provenance").path("anyOf")).hasSize(2);
        var validation=schemas.path("DateMarkingResponse").path("properties").path("validationStatus").path("enum").toString();
        assertThat(validation).contains("VALID","INCOMPLETE","INVALID").doesNotContain("ALLOWED");
        for (var field:java.util.List.of("labeledValue","type","precision","validationStatus","validationReasons","normalizedCutoff"))
            assertThat(schemas.path("DateMarkingResponse").path("properties").has(field)).isTrue();
        assertThat(schemas.path("SourceEvidenceResponse").path("properties").has("quantity")).isFalse();
        assertThat(schemas.path("SourceEvidenceResponse").path("properties").has("receivedAt")).isFalse();
        var productPath="/api/v1/organizations/{organizationId}/products";
        var productOperations=document.path("paths").path(productPath);
        assertThat(productOperations.path("post").path("operationId").asString()).isEqualTo("createProduct");
        assertThat(productOperations.path("get").path("operationId").asString()).isEqualTo("listProducts");
        assertThat(productOperations.path("post").path("responses").has("422")).isTrue();
        var gtinReviewPath=productPath+"/gtin-review";
        assertThat(document.path("paths").path(gtinReviewPath).path("get").path("operationId").asString()).isEqualTo("reviewProductGtin");
        var gtinReviewSchema=schemas.path("GtinReviewResponse");
        assertThat(gtinReviewSchema.path("properties").path("matches").path("items").path("$ref").asString())
                .isEqualTo("#/components/schemas/GtinMatchResponse");
        assertThat(gtinReviewSchema.path("properties").has("hasMore")).isTrue();
        assertThat(gtinReviewSchema.path("properties").path("matchSetRevision").path("type")).anyMatch(value -> value.asString().equals("null"));
        var gtinMatchSchema=schemas.path("GtinMatchResponse");
        for (var field:java.util.List.of("productId","sku","name","status","gtin"))
            assertThat(gtinMatchSchema.path("properties").has(field)).isTrue();
        assertThat(gtinMatchSchema.path("properties").path("status").path("enum").toString()).isEqualTo("[\"ACTIVE\",\"ARCHIVED\"]");
        var createProductRequest=schemas.path("CreateProductRequest");
        for (var field:java.util.List.of("gtinReviewAcknowledged","gtinReviewRevision")) {
            assertThat(createProductRequest.path("properties").has(field)).isTrue();
            assertThat(createProductRequest.path("required")).noneMatch(value -> value.asString().equals(field));
        }
        assertThat(schemas.path("ProductResponse").path("properties").path("gtin").path("type")).anyMatch(value -> value.asString().equals("null"));
        assertThat(schemas.path("ProductResponse").path("properties").path("category").path("enum").toString()).isEqualTo("[\"UNCLASSIFIED\",\"DAIRY\",\"BAKERY\"]");
        assertThat(schemas.path("CreateProductRequest").path("required")).anyMatch(value -> value.asString().equals("category"));
        var classificationPath=productPath+"/{productId}/classification-evidence";
        assertThat(document.path("paths").has(classificationPath)).isFalse();
        var operatorConfirmationPath=classificationPath+"/operator-confirmations";
        assertThat(document.path("paths").path(operatorConfirmationPath).path("get").path("operationId").asString())
                .isEqualTo("getOperatorProductClassificationConfirmation");
        assertThat(document.path("paths").path(operatorConfirmationPath).path("post").path("operationId").asString())
                .isEqualTo("confirmOperatorProductClassification");
        assertThat(document.path("paths").has(productPath+"/{productId}/category-corrections")).isFalse();
        var operatorConfirmationRequest=schemas.path("ConfirmOperatorClassificationRequest");
        for (var field:java.util.List.of("requestId","expectedProductVersion","category","reason")) {
            assertThat(operatorConfirmationRequest.path("properties").has(field)).isTrue();
            assertThat(operatorConfirmationRequest.path("required")).anyMatch(value -> value.asString().equals(field));
        }
        assertThat(schemas.path("OperatorClassificationConfirmationResponse").path("description").asString())
                .contains("not independently verified");
        assertThat(document.path("paths").has(classificationPath+"/{attestationId}/revocation")).isFalse();
        assertThat(schemas.has("SubmitProductClassificationEvidenceRequest")).isFalse();
        assertThat(schemas.has("ProductClassificationEvidenceResponse")).isFalse();
        var eligibilityProperties=schemas.path("EligibilityResponse").path("properties");
        assertThat(eligibilityProperties.has("classificationVerification")).isFalse();
        assertThat(eligibilityProperties.has("approvalVerification")).isFalse();
        assertThat(eligibilityProperties.path("assessmentBasis").path("enum").toString()).isEqualTo("[\"PLATFORM_RULESET\"]");
        assertThat(eligibilityProperties.has("productSku")).isTrue();
        assertThat(schemas.path("EligibilityResponse").path("required")).anyMatch(value -> value.asString().equals("productSku"));
        for (var field:java.util.List.of("productCategory","productTemperatureClass")) {
            assertThat(schemas.path("EligibilityResponse").path("properties").has(field)).isTrue();
            assertThat(schemas.path("EligibilityResponse").path("required")).anyMatch(value -> value.asString().equals(field));
        }
        assertThat(schemas.path("EligibilityEvidenceResponse").path("properties").has("classification")).isTrue();
        for (var field:java.util.List.of("manufacturerSource","dateLabelSource","safetyStatusSource"))
            assertThat(schemas.path("EligibilityEvidenceResponse").path("properties").has(field)).isTrue();
        var archiveProduct=document.path("paths").path(productPath+"/{productId}/archive").path("post");
        assertThat(archiveProduct.path("operationId").asString()).isEqualTo("archiveProduct");
        var productArchiveProperties=schemas.path("ArchiveProductRequest").path("properties");
        for (var field:java.util.List.of("requestId","expectedVersion","reason")) assertThat(productArchiveProperties.has(field)).isTrue();
        for (var field : java.util.Map.of("LaneResponse", "currentCost", "LaneLookupResponse", "lane").entrySet()) {
            var union = schemas.path(field.getKey()).path("properties").path(field.getValue()).path("anyOf");
            assertThat(union).hasSize(2);
            assertThat(union.get(0).path("$ref").asString()).startsWith("#/components/schemas/");
            assertThat(union.get(1).path("type").asString()).isEqualTo("null");
        }
        var temperature = schemas.path("RevisionResponse").path("properties").path("temperatureClass");
        assertThat(temperature.path("enum")).anyMatch(value -> value.isNull());
        var cancellationPath="/api/v1/organizations/{organizationId}/transport-lanes/{laneId}/scheduled-revisions/cancel";
        assertThat(schemas.path("RevisionResponse").path("properties").path("cancellation").path("anyOf")).hasSize(2);
        var cancellationProperties=schemas.path("CancelledRevisionResponse").path("properties");
        for(var field:java.util.List.of("id","revisionId","revision","cancelledByMembershipId","reason","cancelledAt"))
            assertThat(cancellationProperties.has(field)).isTrue();
        var resultProperties=schemas.path("ScheduledRevisionCancellationResponse").path("properties");
        assertThat(resultProperties.has("lane")).isTrue();
        assertThat(resultProperties.has("cancelledRevisions")).isTrue();
        var operation=document.path("paths").path(cancellationPath).path("post");
        assertThat(operation.path("operationId").asString()).isEqualTo("cancelScheduledLaneRevisions");
        assertThat(operation.path("responses").has("200")).isTrue();
        var resolutionPath="/api/v1/organizations/{organizationId}/transport-lanes/{laneId}/scheduled-revisions/cancellation-resolution";
        var resolutionOperation=document.path("paths").path(resolutionPath).path("post");
        assertThat(resolutionOperation.path("operationId").asString()).isEqualTo("resolveScheduledLaneCancellation");
        assertThat(resolutionOperation.path("responses").has("200")).isTrue();
        var resolutionRequest=schemas.path("ScheduledRevisionCancellationResolutionRequest").path("properties");
        assertThat(resolutionRequest.path("reviewedRevisionIds").path("maxItems").asInt()).isEqualTo(384);
        var resolutionProperties=schemas.path("ScheduledRevisionCancellationResolutionResponse").path("properties");
        for(var field:java.util.List.of("lane","decision","reviewedRevisions","hasFutureRevisions","laneChanged"))
            assertThat(resolutionProperties.has(field)).isTrue();
        var reviewedResolution=schemas.path("ReviewedCancellationResolutionResponse").path("properties");
        for(var field:java.util.List.of("revisionId","revision","effectiveAt","status","cancellation"))
            assertThat(reviewedResolution.has(field)).isTrue();

        var archiveImpactPath="/api/v1/organizations/{organizationId}/stores/{storeId}/storage-zones/{zoneId}/archive-impact";
        var archiveImpact=document.path("paths").path(archiveImpactPath).path("get");
        assertThat(archiveImpact.path("operationId").asString()).isEqualTo("previewStorageZoneArchiveImpact");
        assertThat(archiveImpact.path("responses").has("200")).isTrue();
        var impactProperties=schemas.path("ZoneArchiveImpactResponse").path("properties");
        for(var field:java.util.List.of("activeLaneCount","inactiveLaneCount","futureScheduledRevisionCount","activeLocationCount","zoneVersion","impactFingerprint","asOf"))
            assertThat(impactProperties.has(field)).isTrue();
        var archiveOperation=document.path("paths").path("/api/v1/organizations/{organizationId}/stores/{storeId}/storage-zones/{zoneId}/archive").path("post");
        assertThat(archiveOperation.path("requestBody").path("content").path("application/json").path("schema").path("$ref").asString())
                .isEqualTo("#/components/schemas/ArchiveZoneRequest");
        assertThat(schemas.path("ArchiveZoneRequest").path("properties").has("impactFingerprint")).isTrue();
        var locationPath="/api/v1/organizations/{organizationId}/stores/{storeId}/storage-locations";
        assertThat(document.path("paths").path(locationPath).path("post").path("operationId").asString()).isEqualTo("createStorageLocation");
        assertThat(document.path("paths").path(locationPath+"/{locationId}/archive").path("post").path("operationId").asString()).isEqualTo("archiveStorageLocation");
        var locationSchema=schemas.path("StorageLocationResponse").path("properties");
        for(var field:java.util.List.of("id","code","zoneId","temperatureClass","active","usable","version","archivedAt")) assertThat(locationSchema.has(field)).isTrue();
        for(var field:java.util.List.of("quantity","capacity","availableQuantity")) assertThat(locationSchema.has(field)).isFalse();
        assertThat(schemas.path("EligibilityResponse").path("properties").has("locationVersion")).isTrue();

        var transferBase="/api/v1/organizations/{organizationId}/transfers";
        var transferCapabilities=document.path("paths").path(transferBase+"/{transferId}/capabilities").path("get");
        assertThat(transferCapabilities.path("operationId").asString()).isEqualTo("getTransferCapabilities");
        var transferCapabilityProperties=schemas.path("TransferCapabilitiesResponse").path("properties");
        for(var field:java.util.List.of("sourceActions","destinationActions","canReceivePhysicalSettlement","canConfirmPhysicalReturn","historicalSettlementActions"))
            assertThat(transferCapabilityProperties.has(field)).isTrue();
        assertThat(transferCapabilityProperties.path("historicalSettlementActions").path("items").path("enum").toString())
                .isEqualTo("[\"REQUEST_RETURN\",\"CONFIRM_LOSS\",\"OPEN_DISCREPANCY\",\"CLOSE\"]");
        var settlementPositions=document.path("paths").path(transferBase+"/{transferId}/settlement-positions").path("get");
        assertThat(settlementPositions.path("operationId").asString()).isEqualTo("getTransferSettlementPositions");
        var settlementPositionProperties=schemas.path("TransferSettlementPositionVersion").path("properties");
        for(var field:java.util.List.of("lineId","positionId","version")) assertThat(settlementPositionProperties.has(field)).isTrue();
        assertThat(settlementPositionProperties.path("positionId").path("type"))
                .extracting(value -> value.asString()).containsExactly("string", "null");
        assertThat(schemas.path("TransferSettlementPositionVersion").path("required"))
                .anyMatch(value -> value.asString().equals("positionId"));
        var custodyRead=document.path("paths").path(transferBase+"/{transferId}/custody").path("get");
        assertThat(custodyRead.path("operationId").asString()).isEqualTo("getTransferCustodyTimeline");
        assertThat(custodyRead.path("security").get(0).has("session")).isTrue();
        var custodyMovement=schemas.path("TransferCustodyMovement");
        var custodyMovementProperties=custodyMovement.path("properties");
        assertThat(custodyMovement.path("required")).anyMatch(value->value.asString().equals("physicalEventAt"));
        assertThat(custodyMovementProperties.path("physicalEventAt").path("type"))
                .extracting(value->value.asString()).containsExactly("string","null");
        assertThat(custodyMovementProperties.path("physicalEventAt").path("format").asString()).isEqualTo("date-time");
        assertThat(custodyMovementProperties.has("recordedAt")).isTrue();

        var inventory="/api/v1/organizations/{organizationId}/stores/{storeId}/inventory";
        var inventoryPaths=document.path("paths");
        var redrivePath=inventory+"/outbox/parked-events";
        assertThat(inventoryPaths.path(redrivePath).path("get").path("operationId").asString())
                .isEqualTo("listParkedInventoryOutboxEvents");
        assertThat(inventoryPaths.path(redrivePath).path("get").path("responses").path("200").path("content")
                .path("application/json").path("schema").path("$ref").asString())
                .isEqualTo("#/components/schemas/InventoryParkedPage");
        var redrive=inventoryPaths.path(redrivePath+"/{eventId}/redrives").path("post");
        assertThat(redrive.path("operationId").asString()).isEqualTo("requestInventoryOutboxRedrive");
        assertThat(redrive.path("requestBody").path("content").path("application/json").path("schema").path("$ref").asString())
                .isEqualTo("#/components/schemas/InventoryOutboxRedriveRequest");
        var redriveRequired=schemas.path("InventoryOutboxRedriveRequest").path("required");
        for(var field:java.util.List.of("requestId","expectedOriginalClaimVersion","expectedOriginalAttemptCount",
                "sourceFingerprint","reason","evidenceReference"))
            assertThat(redriveRequired).anyMatch(value->value.asString().equals(field));
        var transferParked="/api/v1/organizations/{organizationId}/transfers/outbox/parked-events";
        var transferParkedRead=document.path("paths").path(transferParked).path("get");
        assertThat(transferParkedRead.path("operationId").asString()).isEqualTo("listParkedTransferOutboxEvents");
        assertThat(transferParkedRead.path("responses").has("200")).isTrue();
        assertThat(transferParkedRead.path("security").get(0).has("session")).isTrue();
        assertThat(transferParkedRead.path("responses").path("200").path("content").path("application/json")
                .path("schema").path("$ref").asString()).isEqualTo("#/components/schemas/TransferParkedPage");
        var transferRedrive=document.path("paths").path(transferParked+"/{eventId}/redrives").path("post");
        assertThat(transferRedrive.path("operationId").asString()).isEqualTo("requestTransferOutboxRedrive");
        assertThat(transferRedrive.path("responses").has("200")).isTrue();
        assertThat(transferRedrive.path("security").get(0).has("session")).isTrue();
        assertThat(transferRedrive.path("requestBody").path("content").path("application/json").path("schema").path("$ref").asString())
                .isEqualTo("#/components/schemas/TransferOutboxRedriveRequest");
        var positions=inventoryPaths.path(inventory+"/positions").path("get");
        assertThat(positions.path("operationId").asString()).isEqualTo("listInventoryPositions");
        assertThat(positions.path("security").get(0).has("session")).isTrue();
        assertThat(positions.path("responses").path("200").path("content").path("application/json").path("schema").path("$ref").asString())
                .isEqualTo("#/components/schemas/StockPageResponse");
        assertThat(inventoryPaths.path(inventory+"/available-by-lot").path("get").path("operationId").asString())
                .isEqualTo("listInventoryAvailableByLot");
        var receipt=inventoryPaths.path(inventory+"/receipts").path("post");
        assertThat(receipt.path("operationId").asString()).isEqualTo("receiveInventoryGoods");
        assertThat(receipt.path("responses").has("200")).isTrue();
        assertThat(receipt.path("requestBody").path("content").path("application/json").path("schema").path("$ref").asString())
                .isEqualTo("#/components/schemas/ReceiptRequest");
        var receiptRequired=schemas.path("ReceiptRequest").path("required");
        for(var field:java.util.List.of("requestId","expectedVersion","locationId","productId","lotId","quantity","documentReference","documentLineReference"))
            assertThat(receiptRequired).anyMatch(value->value.asString().equals(field));
        var receiptDocument=inventoryPaths.path(inventory+"/receipt-documents").path("post");
        assertThat(receiptDocument.path("operationId").asString()).isEqualTo("receiveInventoryGoodsDocument");
        assertThat(receiptDocument.path("responses").has("201")).isTrue();
        assertThat(receiptDocument.path("responses").has("200")).isTrue();
        for(var status:java.util.List.of("401","403","404","409","422")) assertThat(receiptDocument.path("responses").has(status)).isTrue();
        assertThat(receiptDocument.path("requestBody").path("content").path("application/json").path("schema").path("$ref").asString())
                .isEqualTo("#/components/schemas/ReceiptDocumentRequest");
        var receiptDocumentSchema=schemas.path("ReceiptDocumentRequest");
        var receiptDocumentRequired=receiptDocumentSchema.path("required");
        for(var field:java.util.List.of("requestId","supplierKey","documentType","documentReference","physicallyReceivedAt","reason","evidenceReference","lines"))
            assertThat(receiptDocumentRequired).anyMatch(value->value.asString().equals(field));
        assertThat(receiptDocumentSchema.path("properties").path("lines").path("minItems").asInt()).isEqualTo(1);
        assertThat(receiptDocumentSchema.path("properties").path("lines").path("maxItems").asInt()).isEqualTo(50);
        var receiptLineRequired=schemas.path("ReceiptDocumentLineRequest").path("required");
        for(var field:java.util.List.of("documentLineReference","locationId","productId","lotId","quantity","expectedVersion"))
            assertThat(receiptLineRequired).anyMatch(value->value.asString().equals(field));
        assertThat(schemas.path("ReceiptDocumentLineRequest").path("properties").path("quantity").path("type").asString()).isEqualTo("integer");
        assertThat(schemas.path("ReceiptDocumentLineRequest").path("properties").path("expectedVersion").path("type").asString()).isEqualTo("integer");
        assertThat(schemas.path("ReceiptDocumentLineResponse").path("properties").path("available").path("type").asString()).isEqualTo("integer");
        var receiptDocumentResponse=receiptDocument.path("responses").path("201").path("content").path("application/json").path("schema").path("$ref");
        assertThat(receiptDocumentResponse.asString()).isEqualTo("#/components/schemas/ReceiptDocumentResponse");
        var receiptResultRequired=schemas.path("ReceiptDocumentResponse").path("required");
        assertThat(receiptResultRequired).extracting(value->value.asString()).contains("receiptId","movementId","lines");
        assertThat(schemas.path("ReceiptDocumentLineResponse").path("required").toString())
                .contains("documentLineReference","positionId","version","onHand","reserved","quarantined","otherBlocked","available","allocationId");
        var receiptDocumentOutcome=inventoryPaths.path(inventory+"/receipt-documents/commands/{requestId}").path("get");
        assertThat(receiptDocumentOutcome.path("operationId").asString()).isEqualTo("getInventoryReceiptDocumentOutcome");
        assertThat(receiptDocumentOutcome.path("responses").path("200").path("content").path("application/json").path("schema").path("$ref").asString())
                .isEqualTo("#/components/schemas/ReceiptDocumentResponse");
        var reservation=inventoryPaths.path(inventory+"/positions/{positionId}/reservations").path("post");
        assertThat(reservation.path("operationId").asString()).isEqualTo("reserveInventoryStock");
        assertThat(reservation.path("requestBody").path("content").path("application/json").path("schema").path("$ref").asString())
                .isEqualTo("#/components/schemas/StockCommandRequest");
        assertThat(schemas.path("StockCommandRequest").path("required").toString())
                .contains("requestId","expectedVersion","quantity","reason","evidenceReference");
        var snapshot=schemas.path("StockSnapshotResponse").path("properties");
        assertThat(snapshot.path("initialization").path("enum").toString()).isEqualTo("[\"NOT_INITIALIZED\",\"INITIALIZED\"]");
        assertThat(snapshot.path("onHand").path("type")).anyMatch(value->value.asString().equals("null"));
        assertThat(snapshot.path("available").path("type")).anyMatch(value->value.asString().equals("null"));
        var outcome=inventoryPaths.path(inventory+"/commands/{operation}/{requestId}").path("get");
        assertThat(outcome.path("operationId").asString()).isEqualTo("getInventoryCommandOutcome");
        assertThat(outcome.path("responses").path("200").path("content").path("application/json").path("schema").path("$ref").asString())
                .isEqualTo("#/components/schemas/InventoryCommandResponse");
        var intentInspection=inventoryPaths.path(inventory+"/command-intents/{intentId}").path("get");
        assertThat(intentInspection.path("operationId").asString()).isEqualTo("inspectInventoryCommandIntent");
        assertThat(intentInspection.path("responses").path("200").path("content").path("application/json").path("schema").path("$ref").asString())
                .isEqualTo("#/components/schemas/IntentInspectionResponse");
        var intentInspectionSchema=schemas.path("IntentInspectionResponse");
        for(var field:java.util.List.of("executionStatus","positionPreview","receiptDocumentPreview","committedOutcome","committedReceiptOutcome"))
            assertThat(intentInspectionSchema.path("required")).anyMatch(value->value.asString().equals(field));
        assertThat(intentInspectionSchema.path("properties").path("executionStatus").path("enum").toString())
                .isEqualTo("[\"PREPARED\",\"COMMITTED_AWAITING_ACKNOWLEDGEMENT\",\"ACKNOWLEDGED\",\"REVIEWED\",\"CONFLICT\"]");
        assertThat(intentInspectionSchema.path("properties").path("positionPreview").path("anyOf")).hasSize(2);
        assertThat(intentInspectionSchema.path("properties").path("receiptDocumentPreview").path("anyOf")).hasSize(2);
        var intentStatus=inventoryPaths.path(inventory+"/command-intents/{intentId}/status").path("get");
        assertThat(intentStatus.path("operationId").asString()).isEqualTo("getInventoryCommandIntentStatus");
        var intentStatusSchema=schemas.path("IntentStatusResponse");
        for(var field:java.util.List.of("executionStatus","committedOutcome","committedReceiptOutcome"))
            assertThat(intentStatusSchema.path("required")).anyMatch(value->value.asString().equals(field));
        assertThat(intentStatusSchema.path("properties").has("positionPreview")).isFalse();
        assertThat(intentStatusSchema.path("properties").has("receiptDocumentPreview")).isFalse();
        assertThat(inventoryPaths.path(inventory+"/reconciliations").path("post").path("operationId").asString())
                .isEqualTo("reconcileInventory");
        assertThat(inventoryPaths.path(inventory+"/reconciliations/{runId}/findings").path("get").path("operationId").asString())
                .isEqualTo("listInventoryReconciliationFindings");
        var projectionRepair=inventoryPaths.path(inventory+"/reconciliations/{runId}/positions/{positionId}/projection-repair").path("post");
        assertThat(projectionRepair.path("operationId").asString()).isEqualTo("repairInventoryProjection");
        assertThat(projectionRepair.path("requestBody").path("content").path("application/json").path("schema").path("$ref").asString())
                .isEqualTo("#/components/schemas/ProjectionRepairRequest");
        assertThat(projectionRepair.path("responses").path("200").path("content").path("application/json").path("schema").path("$ref").asString())
                .isEqualTo("#/components/schemas/InventoryCommandResponse");
        var repairRequired=schemas.path("ProjectionRepairRequest").path("required");
        for (var field:java.util.List.of("requestId","expectedVersion","reason","evidenceReference"))
            assertThat(repairRequired).anyMatch(value->value.asString().equals(field));
    }
}
