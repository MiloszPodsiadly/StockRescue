package com.stockrescue.inventory.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;

import com.stockrescue.access.application.AccessPolicy;
import com.stockrescue.access.application.EffectivePermissions.StoreAction;
import com.stockrescue.access.application.OrganizationUnavailableException;
import com.stockrescue.access.application.StaffService;
import com.stockrescue.catalog.application.*;
import com.stockrescue.catalog.application.FoodSafetyProductClassificationConfirmation.ProductProfile;
import com.stockrescue.catalog.application.FoodSafetyProductClassificationConfirmation.SourceType;
import com.stockrescue.catalog.domain.EvidenceProvenance;
import com.stockrescue.catalog.domain.ProductCategory;
import com.stockrescue.inventory.application.InventoryCommands.*;
import com.stockrescue.inventory.application.InventoryCommandIntentService;
import com.stockrescue.inventory.application.InventoryChangeProcessor;
import com.stockrescue.inventory.application.InventoryOutboxRedriveService;
import com.stockrescue.inventory.application.InventoryOutboxRedriveService.ParkedDiagnostic;
import com.stockrescue.inventory.application.InventoryOutboxRedriveService.RedriveRequest;
import com.stockrescue.inventory.application.InventoryOutboxRedriveService.RedriveResult;
import com.stockrescue.inventory.domain.InventoryFailure;
import com.stockrescue.inventory.domain.InventoryFailure.Kind;
import com.stockrescue.inventory.domain.StockBuckets;
import com.stockrescue.inventory.persistence.InventoryRepository;
import com.stockrescue.inventory.persistence.InventoryRepository.CommandReceipt;
import com.stockrescue.inventory.application.InventoryReadModels.Movement;
import com.stockrescue.inventory.domain.InventoryOperation;
import com.stockrescue.inventory.messaging.InventoryChangeListener;
import com.stockrescue.inventory.messaging.InventoryConsumerFailure;
import com.stockrescue.inventory.messaging.InventoryEventCodec;
import com.stockrescue.inventory.messaging.InventoryMessagingMetrics;
import com.stockrescue.inventory.messaging.InventoryMessagingStartup;
import com.stockrescue.inventory.messaging.InventoryOutboxRelay;
import com.stockrescue.inventory.messaging.InventoryStockChangedEvent;
import com.stockrescue.inventory.persistence.InventoryOutboxRepository;
import com.stockrescue.inventory.persistence.InventoryOutboxRedriveRepository;
import com.stockrescue.inventory.messaging.InventoryMessagingHealthIndicator;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.kafka.support.SendResult;
import com.stockrescue.stores.application.OperationalConfiguration.TemperatureClass;
import com.stockrescue.stores.application.StoreService;
import com.stockrescue.support.InfrastructureTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.ObjectMapper;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;

// Let all synchronized commands reach PostgreSQL rather than timing out in the small connection pool.
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.NONE,properties={"spring.datasource.hikari.connection-timeout=30000",
        "stockrescue.inventory.outbox-relay.enabled=false","stockrescue.inventory.outbox-relay.lease-duration=14s",
        "stockrescue.inventory.outbox-relay.claim-size=25",
        "stockrescue.inventory.messaging.consumer-retry-initial=1s","stockrescue.inventory.messaging.consumer-retry-maximum=2s",
        "stockrescue.inventory.messaging.consumer-blocked-retry-interval=2s",
        "stockrescue.inventory.messaging.topic=stockrescue.inventory.events.inventory-commands-test",
        "spring.kafka.consumer.group-id=stockrescue-inventory-commands-test"})
@Import(InventoryCommandsTest.TimeConfiguration.class)
class InventoryCommandsTest extends InfrastructureTestBase {
    private static final Instant NOW=Instant.parse("2026-11-12T10:00:00Z");
    private static final Set<UUID> TEST_ORGANIZATIONS=ConcurrentHashMap.newKeySet();
    @Autowired private InventoryService service;
    @Autowired private InventoryCommandIntentService commandIntents;
    @Autowired private InventoryReconciliationService reconciliation;
    @Autowired private InventoryRepository inventory;
    @Autowired private AccessPolicy access;
    @Autowired private FoodSafetyEvaluationService safety;
    @Autowired private FoodSafetyProductClassificationConfirmationService classification;
    @Autowired private LotService lots;
    @Autowired private StaffService staff;
    @Autowired private StoreService storeService;
    @Autowired private JdbcClient jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private TransactionTemplate transactions;
    @Autowired private TestClock clock;
    @Autowired private InventoryChangeProcessor changeProcessor;
    @Autowired private InventoryEventCodec eventCodec;
    @Autowired private InventoryOutboxRepository outbox;
    @MockitoSpyBean private InventoryOutboxRedriveRepository redrives;
    @Autowired private InventoryOutboxRedriveService redriveService;
    @Autowired private InventoryMessagingMetrics messagingMetrics;
    @Autowired private InventoryMessagingStartup messagingStartup;
    @Autowired private InventoryMessagingHealthIndicator inventoryMessagingHealth;
    @MockitoSpyBean private KafkaTemplate kafka;
    @Autowired private KafkaListenerEndpointRegistry listeners;
    @Autowired private InventoryOutboxRelay relay;
    @Autowired private InventoryChangeListener changeListener;
    @MockitoSpyBean private DataSource dataSource;
    @org.springframework.beans.factory.annotation.Value("${stockrescue.inventory.messaging.topic}") private String inventoryTopic;
    @org.springframework.beans.factory.annotation.Value("${spring.kafka.consumer.group-id}") private String inventoryConsumerGroup;
    private Fixture f;

    @BeforeEach void prepare() {
        clock.set(NOW); MDC.put("correlationId",UUID.randomUUID().toString());
        if(!messagingStartup.listenerRunning()) resumeInventoryConsumer();
        await().atMost(Duration.ofSeconds(15)).until(messagingStartup::listenerRunning);
        // The append-only Testcontainers database is shared with test classes that use
        // different Kafka topics. Drain only this class's organizations so unrelated topics
        // cannot leak records into this consumer group or block its setup.
        var priorOrganizations=List.copyOf(TEST_ORGANIZATIONS);
        if(!priorOrganizations.isEmpty()) {
            // A deliberately parked event is terminal until an audited redrive and must not
            // block setup. Every other published event for these organizations must reach inbox.
            await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
                relay.dispatchOnce();
                assertThat(claimableUnpublishedEventCount(priorOrganizations)).isZero();
                assertThat(unhandledPublishedEventCount(priorOrganizations))
                        .as("Unresolved published events %s; consumer failures %s; health %s",
                                unhandledPublishedEventDetails(priorOrganizations),messagingMetrics.failedRecords(),
                                inventoryMessagingHealth.health().getStatus())
                        .isZero();
            });
        }
        f=new Fixture();
        TEST_ORGANIZATIONS.add(f.org);
        TEST_ORGANIZATIONS.add(f.otherOrg);
    }
    @AfterEach void clear() { MDC.remove("correlationId"); clock.set(NOW); }

    private void haltInventoryConsumer() {
        messagingStartup.halt();
        var container=listeners.getListenerContainer("inventory-change-projection");
        await().atMost(Duration.ofSeconds(10)).until(()->container==null
                || !container.isRunning() && messagingStartup.state()==InventoryMessagingStartup.State.HALTED);
    }

    private void resumeInventoryConsumer() {
        messagingStartup.resume();
        await().atMost(Duration.ofSeconds(15)).until(()->messagingStartup.listenerRunning()
                && messagingStartup.state()==InventoryMessagingStartup.State.RUNNING);
    }

    @Test void preparedSaleSurvivesLostResponseAndExactRecoveryDoesNotPostAnotherMovement() {
        var received=receive(5);
        UUID requestId=UUID.randomUUID(),prepareId=UUID.randomUUID();
        var payload=new InventoryCommandIntentService.PositionPayload(requestId,received.positionId(),null,received.positionVersion(),2L,
                "Record two sold units after register close","pos:sale-42");
        var request=new InventoryCommandIntentService.PrepareRequest(prepareId,"SALE",json.valueToTree(payload));
        var prepared=commandIntents.prepare(f.owner,f.org,f.store,request);
        assertThat(prepared.state()).isEqualTo("PENDING");
        assertThat(prepared.requestId()).isEqualTo(requestId);
        assertThat(commandIntents.prepare(f.owner,f.org,f.store,request)).isEqualTo(prepared);
        assertThat(commandIntents.pending(f.owner,f.org,f.store).items()).containsExactly(prepared);
        assertThat(commandIntents.pending(f.peer,f.org,f.store).items()).isEmpty();

        long movementsBeforeInspection=count("stock_movement");
        var preview=commandIntents.inspect(f.owner,f.org,f.store,prepared.id());
        assertThat(preview.executionStatus()).isEqualTo(InventoryCommandIntentService.InspectionStatus.PREPARED);
        assertThat(preview.positionPreview()).isEqualTo(payload);
        assertThat(preview.receiptDocumentPreview()).isNull();
        assertThat(preview.committedOutcome()).isNull();
        assertThat(count("stock_movement")).isEqualTo(movementsBeforeInspection);
        assertThatThrownBy(()->commandIntents.inspect(f.peer,f.org,f.store,prepared.id()))
                .isInstanceOf(OrganizationUnavailableException.class);

        long movementsBefore=count("stock_movement"),linesBefore=count("stock_movement_line"),eventsBefore=count("inventory_outbox_event");
        var first=commandIntents.execute(f.owner,f.org,f.store,prepared.id());
        assertThat(first.outcome()).isInstanceOf(Result.class);
        var firstResult=(Result)first.outcome();
        assertThat(first.requestId()).isEqualTo(requestId);
        assertThat(firstResult.buckets()).isEqualTo(new StockBuckets(3,0,0,0));
        var replay=commandIntents.execute(f.owner,f.org,f.store,prepared.id());
        assertThat(replay.outcome()).isEqualTo(firstResult);
        var recovered=commandIntents.inspect(f.owner,f.org,f.store,prepared.id());
        assertThat(recovered.executionStatus()).isEqualTo(InventoryCommandIntentService.InspectionStatus.COMMITTED_AWAITING_ACKNOWLEDGEMENT);
        assertThat(recovered.executedAt()).isNotNull();
        assertThat(recovered.positionPreview()).isEqualTo(payload);
        assertThat(recovered.committedOutcome()).isEqualTo(firstResult);
        assertThat(recovered.committedReceiptOutcome()).isNull();
        assertThat(count("stock_movement")-movementsBefore).isEqualTo(1);
        assertThat(count("stock_movement_line")-linesBefore).isEqualTo(1);
        assertThat(count("inventory_outbox_event")-eventsBefore).isEqualTo(1);
        assertThat(commandIntents.pending(f.owner,f.org,f.store).items()).containsExactly(prepared);
        assertThat(commandIntents.acknowledge(f.owner,f.org,f.store,prepared.id()).state()).isEqualTo("ACKNOWLEDGED");
        assertThat(commandIntents.inspect(f.owner,f.org,f.store,prepared.id()).executionStatus())
                .isEqualTo(InventoryCommandIntentService.InspectionStatus.ACKNOWLEDGED);
        assertThat(commandIntents.pending(f.owner,f.org,f.store).items()).isEmpty();
    }

    @Test void unrelatedCommandWithReusedRequestIdCannotAcknowledgePreparedIntent() {
        var received=receive(5);
        UUID requestId=UUID.randomUUID();
        var preparedPayload=new InventoryCommandIntentService.PositionPayload(requestId,received.positionId(),null,
                received.positionVersion(),2L,"Prepared two-unit sale","pos:prepared-sale");
        var prepared=commandIntents.prepare(f.owner,f.org,f.store,new InventoryCommandIntentService.PrepareRequest(
                UUID.randomUUID(),"SALE",json.valueToTree(preparedPayload)));
        var unrelated=service.recordSale(f.owner,f.org,f.store,new StockChange(requestId,received.positionId(),
                received.positionVersion(),1L,"Unrelated one-unit sale","pos:other-sale"));

        assertThat(unrelated.buckets()).isEqualTo(new StockBuckets(4,0,0,0));
        assertThatThrownBy(()->commandIntents.acknowledge(f.owner,f.org,f.store,prepared.id()))
                .isInstanceOf(InventoryFailure.class).extracting(error->((InventoryFailure)error).kind()).isEqualTo(Kind.CONFLICT);
        assertThatThrownBy(()->commandIntents.execute(f.owner,f.org,f.store,prepared.id()))
                .isInstanceOf(InventoryFailure.class).extracting(error->((InventoryFailure)error).kind()).isEqualTo(Kind.IDEMPOTENCY_CONFLICT);
        assertThat(commandIntents.pending(f.owner,f.org,f.store).items()).containsExactly(prepared);
        assertThat(snapshot(received).buckets()).isEqualTo(new StockBuckets(4,0,0,0));
    }

    @Test void preparedHoldAndNegativeAdjustmentReplayTheirOriginalCommandsOnlyOnce() {
        var heldPosition=receive(5);
        UUID holdRequestId=UUID.randomUUID();
        var holdPayload=new InventoryCommandIntentService.PositionPayload(holdRequestId,heldPosition.positionId(),null,
                heldPosition.positionVersion(),2L,"Hold two units for a safety review","case:hold-recovery");
        var hold=commandIntents.prepare(f.owner,f.org,f.store,new InventoryCommandIntentService.PrepareRequest(
                UUID.randomUUID(),"HOLD",json.valueToTree(holdPayload)));
        long holdMovements=count("stock_movement"),holdLines=count("stock_movement_line"),holdAllocations=count("stock_allocation"),holdEvents=count("inventory_outbox_event");
        var held=commandIntents.execute(f.owner,f.org,f.store,hold.id());
        assertThat(commandIntents.execute(f.owner,f.org,f.store,hold.id()).outcome()).isEqualTo(held.outcome());
        assertThat(held.requestId()).isEqualTo(holdRequestId);
        assertThat(((Result)held.outcome()).buckets()).isEqualTo(new StockBuckets(5,0,0,2));
        assertThat(count("stock_movement")-holdMovements).isEqualTo(1);
        assertThat(count("stock_movement_line")-holdLines).isEqualTo(1);
        assertThat(count("stock_allocation")-holdAllocations).isEqualTo(1);
        assertThat(count("inventory_outbox_event")-holdEvents).isEqualTo(1);

        var adjustedPosition=service.receiveGoods(f.owner,f.org,f.store,
                receipt(new PositionReference(f.secondLocation,f.product,f.lot),5));
        UUID adjustmentRequestId=UUID.randomUUID();
        var adjustmentPayload=new InventoryCommandIntentService.PositionPayload(adjustmentRequestId,adjustedPosition.positionId(),null,
                adjustedPosition.positionVersion(),-2L,"Corrected the physical count after recount","count-sheet:recovery");
        var adjustment=commandIntents.prepare(f.owner,f.org,f.store,new InventoryCommandIntentService.PrepareRequest(
                UUID.randomUUID(),"ADJUST",json.valueToTree(adjustmentPayload)));
        long adjustmentMovements=count("stock_movement"),adjustmentLines=count("stock_movement_line"),adjustmentEvents=count("inventory_outbox_event");
        var corrected=commandIntents.execute(f.owner,f.org,f.store,adjustment.id());
        assertThat(commandIntents.execute(f.owner,f.org,f.store,adjustment.id()).outcome()).isEqualTo(corrected.outcome());
        assertThat(corrected.requestId()).isEqualTo(adjustmentRequestId);
        assertThat(((Result)corrected.outcome()).buckets()).isEqualTo(new StockBuckets(3,0,0,0));
        assertThat(count("stock_movement")-adjustmentMovements).isEqualTo(1);
        assertThat(count("stock_movement_line")-adjustmentLines).isEqualTo(1);
        assertThat(count("inventory_outbox_event")-adjustmentEvents).isEqualTo(1);
    }

    @Test void rejectedIntentMustBeReviewedAndCannotLaterExecuteItsOriginalRequest() {
        var received=receive(2);
        UUID requestId=UUID.randomUUID();
        var payload=new InventoryCommandIntentService.PositionPayload(requestId,received.positionId(),null,
                received.positionVersion(),3L,"Reject an oversubscribed sale","pos:rejected-sale");
        var prepared=commandIntents.prepare(f.owner,f.org,f.store,new InventoryCommandIntentService.PrepareRequest(
                UUID.randomUUID(),"SALE",json.valueToTree(payload)));
        assertThatThrownBy(()->commandIntents.execute(f.owner,f.org,f.store,prepared.id()))
                .isInstanceOf(InventoryFailure.class).extracting(error->((InventoryFailure)error).kind()).isEqualTo(Kind.INSUFFICIENT_STOCK);
        assertThat(commandIntents.pending(f.owner,f.org,f.store).items()).containsExactly(prepared);
        assertThat(commandIntents.reviewRejected(f.owner,f.org,f.store,prepared.id()).state()).isEqualTo("REVIEWED");
        assertThat(commandIntents.status(f.owner,f.org,f.store,prepared.id()).executionStatus())
                .isEqualTo(InventoryCommandIntentService.InspectionStatus.REVIEWED);
        assertThatThrownBy(()->commandIntents.acknowledge(f.owner,f.org,f.store,prepared.id()))
                .isInstanceOf(InventoryFailure.class).extracting(error->((InventoryFailure)error).kind()).isEqualTo(Kind.CONFLICT);
        assertThatThrownBy(()->commandIntents.execute(f.owner,f.org,f.store,prepared.id()))
                .isInstanceOf(InventoryFailure.class).extracting(error->((InventoryFailure)error).kind()).isEqualTo(Kind.CONFLICT);
        assertThat(commandIntents.pending(f.owner,f.org,f.store).items()).isEmpty();
        assertThat(inventory.command(f.org,f.owner,InventoryOperation.SALE,requestId)).isEmpty();
    }

    @Test void preparedReservationReleaseStillChecksAllocationOwnershipAtExecution() {
        var received=receive(4);
        var reservation=service.reserveStock(f.operator,f.org,f.store,change(received.positionId(),2));
        var current=service.snapshot(f.peer,f.org,f.store,received.positionId());
        UUID requestId=UUID.randomUUID();
        var payload=new InventoryCommandIntentService.PositionPayload(requestId,received.positionId(),reservation.allocationId(),
                current.version(),1L,"Release only an allocation owned by this operator","case:foreign-reservation");
        var prepared=commandIntents.prepare(f.peer,f.org,f.store,new InventoryCommandIntentService.PrepareRequest(
                UUID.randomUUID(),"RELEASE",json.valueToTree(payload)));
        long movementsBefore=count("stock_movement"),linesBefore=count("stock_movement_line");
        assertThatThrownBy(()->commandIntents.execute(f.peer,f.org,f.store,prepared.id())).isInstanceOf(AccessDeniedException.class);
        assertThat(commandIntents.pending(f.peer,f.org,f.store).items()).containsExactly(prepared);
        assertThat(snapshot(received).buckets()).isEqualTo(new StockBuckets(4,2,0,0));
        assertThat(count("stock_movement")).isEqualTo(movementsBefore);
        assertThat(count("stock_movement_line")).isEqualTo(linesBefore);
        assertThat(inventory.command(f.org,f.peer,InventoryOperation.RELEASE,requestId)).isEmpty();
        assertThat(commandIntents.reviewRejected(f.peer,f.org,f.store,prepared.id()).state()).isEqualTo("REVIEWED");
    }

    @Test void preparedIntentCannotExecuteAfterItsStoreGrantIsRevoked() {
        var received=receive(4);
        var current=service.snapshot(f.operator,f.org,f.store,received.positionId());
        UUID requestId=UUID.randomUUID();
        var payload=new InventoryCommandIntentService.PositionPayload(requestId,received.positionId(),null,current.version(),1L,
                "Reserve only while current inventory permission remains active","case:revoked-grant");
        var prepared=commandIntents.prepare(f.operator,f.org,f.store,new InventoryCommandIntentService.PrepareRequest(
                UUID.randomUUID(),"RESERVE",json.valueToTree(payload)));
        staff.revokeGrant(f.owner,f.org,f.operatorMember,f.store,0,0,"Inventory assignment ended");

        assertThatThrownBy(()->commandIntents.execute(f.operator,f.org,f.store,prepared.id()))
                .isInstanceOf(OrganizationUnavailableException.class);
        assertThatThrownBy(()->commandIntents.status(f.operator,f.org,f.store,prepared.id()))
                .isInstanceOf(OrganizationUnavailableException.class);
        assertThat(snapshot(received).buckets()).isEqualTo(new StockBuckets(4,0,0,0));
        assertThat(inventory.command(f.org,f.operator,InventoryOperation.RESERVE,requestId)).isEmpty();
        assertThat(jdbc.sql("SELECT state FROM stockrescue.inventory_command_intent WHERE id=:id")
                .param("id",prepared.id()).query(String.class).single()).isEqualTo("PENDING");
    }

    @Test void preparedIntentPayloadCannotBeInspectedAfterWritePermissionIsDowngraded() {
        var received=receive(4);
        var current=service.snapshot(f.operator,f.org,f.store,received.positionId());
        var payload=new InventoryCommandIntentService.PositionPayload(UUID.randomUUID(),received.positionId(),null,current.version(),1L,
                "Inspect only while current inventory permission remains active","case:permission-downgrade");
        var prepared=commandIntents.prepare(f.operator,f.org,f.store,new InventoryCommandIntentService.PrepareRequest(
                UUID.randomUUID(),"RESERVE",json.valueToTree(payload)));
        staff.grant(f.owner,f.org,f.operatorMember,f.store,
                com.stockrescue.access.application.EffectivePermissions.StoreRole.READ_ONLY_ANALYST,0,0L,
                "Inventory write access was removed");

        assertThatThrownBy(()->commandIntents.inspect(f.operator,f.org,f.store,prepared.id()))
                .isInstanceOf(AccessDeniedException.class);
        var status=commandIntents.status(f.operator,f.org,f.store,prepared.id());
        assertThat(status.executionStatus()).isEqualTo(InventoryCommandIntentService.InspectionStatus.PREPARED);
        assertThat(status.committedOutcome()).isNull();
        assertThat(status.committedReceiptOutcome()).isNull();
        assertThatThrownBy(()->commandIntents.execute(f.operator,f.org,f.store,prepared.id()))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->commandIntents.acknowledge(f.operator,f.org,f.store,prepared.id()))
                .isInstanceOf(InventoryFailure.class).extracting(error->((InventoryFailure)error).kind()).isEqualTo(Kind.CONFLICT);
        assertThat(commandIntents.pending(f.operator,f.org,f.store).items()).containsExactly(prepared);
        assertThat(snapshot(received).buckets()).isEqualTo(new StockBuckets(4,0,0,0));
        assertThatThrownBy(()->commandIntents.status(f.peer,f.org,f.store,prepared.id()))
                .isInstanceOf(OrganizationUnavailableException.class);
        assertThatThrownBy(()->commandIntents.status(f.operator,f.org,UUID.randomUUID(),prepared.id()))
                .isInstanceOf(OrganizationUnavailableException.class);
        assertThatThrownBy(()->commandIntents.status(f.operator,UUID.randomUUID(),f.store,prepared.id()))
                .isInstanceOf(OrganizationUnavailableException.class);
    }

    @Test void committedCommandCanBeRecoveredReadOnlyAfterWritePermissionIsDowngraded() {
        var received=receive(4);
        var current=service.snapshot(f.operator,f.org,f.store,received.positionId());
        UUID requestId=UUID.randomUUID();
        var payload=new InventoryCommandIntentService.PositionPayload(requestId,received.positionId(),null,current.version(),1L,
                "Reserve one unit before role change","case:committed-permission-downgrade");
        var prepared=commandIntents.prepare(f.operator,f.org,f.store,new InventoryCommandIntentService.PrepareRequest(
                UUID.randomUUID(),"RESERVE",json.valueToTree(payload)));
        long movementsBefore=count("stock_movement"),eventsBefore=count("inventory_outbox_event"),receiptsBefore=count("inventory_command_receipt");
        var executed=commandIntents.execute(f.operator,f.org,f.store,prepared.id());
        var expected=(Result)executed.outcome();
        staff.grant(f.owner,f.org,f.operatorMember,f.store,
                com.stockrescue.access.application.EffectivePermissions.StoreRole.READ_ONLY_ANALYST,0,0L,
                "Inventory write access was removed after command execution");

        assertThat(commandIntents.pending(f.operator,f.org,f.store).items()).containsExactly(prepared);
        assertThatThrownBy(()->commandIntents.inspect(f.operator,f.org,f.store,prepared.id()))
                .isInstanceOf(AccessDeniedException.class);
        var status=commandIntents.status(f.operator,f.org,f.store,prepared.id());
        assertThat(status.executionStatus()).isEqualTo(InventoryCommandIntentService.InspectionStatus.COMMITTED_AWAITING_ACKNOWLEDGEMENT);
        assertThat(status.committedOutcome()).isEqualTo(expected);
        assertThat(status.committedReceiptOutcome()).isNull();
        assertThat(count("stock_movement")-movementsBefore).isEqualTo(1);
        assertThat(count("inventory_outbox_event")-eventsBefore).isEqualTo(1);
        assertThat(count("inventory_command_receipt")-receiptsBefore).isEqualTo(1);
        assertThat(commandIntents.acknowledge(f.operator,f.org,f.store,prepared.id()).state()).isEqualTo("ACKNOWLEDGED");
        assertThat(snapshot(received).buckets()).isEqualTo(expected.buckets());
        assertThat(count("stock_movement")-movementsBefore).isEqualTo(1);
        assertThat(count("inventory_outbox_event")-eventsBefore).isEqualTo(1);
        assertThat(commandIntents.status(f.operator,f.org,f.store,prepared.id()).executionStatus())
                .isEqualTo(InventoryCommandIntentService.InspectionStatus.ACKNOWLEDGED);
    }

    @Test void preparedReceiptDocumentCanBeRecoveredWithoutSelectingAnInventoryPosition() {
        UUID requestId=UUID.randomUUID();
        var payload=new InventoryCommandIntentService.ReceiptPayload(requestId,"supplier:intent","DELIVERY_NOTE","intent-receipt",
                NOW.minusSeconds(30),"Reviewed the physical supplier lines","supplier:delivery-intent",
                List.of(new InventoryCommandIntentService.ReceiptLinePayload("line-1",f.location,f.product,f.lot,4L,0L),
                        new InventoryCommandIntentService.ReceiptLinePayload("line-2",f.secondLocation,f.product,f.lot,3L,0L)));
        var prepared=commandIntents.prepare(f.owner,f.org,f.store,new InventoryCommandIntentService.PrepareRequest(
                UUID.randomUUID(),"RECEIPT_DOCUMENT",json.valueToTree(payload)));
        var preview=commandIntents.inspect(f.owner,f.org,f.store,prepared.id());
        assertThat(preview.executionStatus()).isEqualTo(InventoryCommandIntentService.InspectionStatus.PREPARED);
        assertThat(preview.positionPreview()).isNull();
        assertThat(preview.receiptDocumentPreview()).isEqualTo(payload);
        assertThat(preview.committedReceiptOutcome()).isNull();
        long movementsBefore=count("stock_movement"),linesBefore=count("stock_movement_line"),receiptsBefore=count("goods_receipt"),
                receiptLinesBefore=count("goods_receipt_line"),eventsBefore=count("inventory_outbox_event");
        var execution=commandIntents.execute(f.owner,f.org,f.store,prepared.id());
        assertThat(execution.requestId()).isEqualTo(requestId);
        assertThat(execution.outcome()).isInstanceOf(ReceiptDocumentResult.class);
        var result=(ReceiptDocumentResult)execution.outcome();
        assertThat(result.lines()).extracting(ReceiptDocumentLineResult::documentLineReference).containsExactly("line-1","line-2");
        assertThat(result.lines()).extracting(ReceiptDocumentLineResult::buckets)
                .containsExactly(new StockBuckets(4,0,0,0),new StockBuckets(3,0,0,0));
        assertThat(commandIntents.execute(f.owner,f.org,f.store,prepared.id()).outcome()).isEqualTo(result);
        assertThat(count("goods_receipt")-receiptsBefore).isEqualTo(1);
        assertThat(count("goods_receipt_line")-receiptLinesBefore).isEqualTo(2);
        assertThat(count("stock_movement")-movementsBefore).isEqualTo(1);
        assertThat(count("stock_movement_line")-linesBefore).isEqualTo(2);
        assertThat(count("inventory_outbox_event")-eventsBefore).isEqualTo(2);
        var recovered=commandIntents.inspect(f.owner,f.org,f.store,prepared.id());
        assertThat(recovered.executionStatus()).isEqualTo(InventoryCommandIntentService.InspectionStatus.COMMITTED_AWAITING_ACKNOWLEDGEMENT);
        assertThat(recovered.committedReceiptOutcome()).isEqualTo(result);
        assertThat(recovered.committedOutcome()).isNull();
        var status=commandIntents.status(f.owner,f.org,f.store,prepared.id());
        assertThat(status.executionStatus()).isEqualTo(InventoryCommandIntentService.InspectionStatus.COMMITTED_AWAITING_ACKNOWLEDGEMENT);
        assertThat(status.committedReceiptOutcome()).isEqualTo(result);
        assertThat(status.committedOutcome()).isNull();
        assertThat(commandIntents.acknowledge(f.owner,f.org,f.store,prepared.id()).state()).isEqualTo("ACKNOWLEDGED");
    }

    @Test void intentPreparationEnforcesOneUnresolvedSubjectAndDoesNotExposeOtherActorsDrafts() {
        var received=receive(4);
        var firstPayload=new InventoryCommandIntentService.PositionPayload(UUID.randomUUID(),received.positionId(),null,
                received.positionVersion(),1L,"Hold one unit for review","case:first");
        var first=commandIntents.prepare(f.owner,f.org,f.store,new InventoryCommandIntentService.PrepareRequest(
                UUID.randomUUID(),"HOLD",json.valueToTree(firstPayload)));
        var secondPayload=new InventoryCommandIntentService.PositionPayload(UUID.randomUUID(),received.positionId(),null,
                received.positionVersion(),1L,"Reserve one unit under a second request","case:second");
        assertThatThrownBy(()->commandIntents.prepare(f.owner,f.org,f.store,new InventoryCommandIntentService.PrepareRequest(
                UUID.randomUUID(),"RESERVE",json.valueToTree(secondPayload))))
                .isInstanceOf(InventoryFailure.class).extracting(error->((InventoryFailure)error).kind()).isEqualTo(Kind.CONFLICT);
        assertThat(commandIntents.pending(f.peer,f.org,f.store).items()).isEmpty();
        assertThatThrownBy(()->commandIntents.execute(f.peer,f.org,f.store,first.id())).isInstanceOf(OrganizationUnavailableException.class);
        assertThat(commandIntents.pending(f.owner,f.org,f.store).items()).containsExactly(first);
    }

    @Test void pendingIntentRecoveryListIsPagedAndCanCheckOneExactSubject() {
        var subjects=new ArrayList<String>();
        for(int index=0;index<102;index++) {
            String subject="position:"+UUID.randomUUID();subjects.add(subject);
            insertPendingIntent(f.owner,f.ownerMember,subject);
        }

        var first=commandIntents.pending(f.owner,f.org,f.store,0,100,null);
        var second=commandIntents.pending(f.owner,f.org,f.store,100,100,null);
        var exact=commandIntents.pending(f.owner,f.org,f.store,0,1,subjects.get(0));
        assertThat(first.items()).hasSize(100);
        assertThat(first.hasMore()).isTrue();
        assertThat(second.items()).hasSize(2);
        assertThat(second.hasMore()).isFalse();
        assertThat(exact.items()).singleElement().extracting(InventoryCommandIntentService.Summary::subject).isEqualTo(subjects.get(0));
        assertThat(exact.hasMore()).isFalse();
        assertThatThrownBy(()->commandIntents.pending(f.owner,f.org,f.store,10001,100,null))
                .isInstanceOf(InventoryFailure.class).extracting(error->((InventoryFailure)error).kind()).isEqualTo(Kind.INVALID_REQUEST);
    }

    @Test void intentPreparationChecksCurrentPermissionAndPositionBeforeSavingARecoverableDraft() {
        UUID requestId=UUID.randomUUID();
        var payload=new InventoryCommandIntentService.PositionPayload(requestId,UUID.randomUUID(),null,0L,1L,
                "Review an inventory position","case:unknown-position");
        var request=new InventoryCommandIntentService.PrepareRequest(UUID.randomUUID(),"SALE",json.valueToTree(payload));

        assertThatThrownBy(()->commandIntents.prepare(f.analyst,f.org,f.store,request)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->commandIntents.prepare(f.owner,f.org,f.store,request)).isInstanceOf(OrganizationUnavailableException.class);
        assertThat(count("inventory_command_intent")).isZero();
    }

    @Test void simultaneousPreparationsForOnePositionLeaveOneRecoverableIntent() throws Exception {
        var received=receive(5);
        var firstPayload=new InventoryCommandIntentService.PositionPayload(UUID.randomUUID(),received.positionId(),null,
                received.positionVersion(),1L,"Reserve one unit in the first tab","tab:first");
        var secondPayload=new InventoryCommandIntentService.PositionPayload(UUID.randomUUID(),received.positionId(),null,
                received.positionVersion(),1L,"Reserve one unit in the second tab","tab:second");
        var firstRequest=new InventoryCommandIntentService.PrepareRequest(UUID.randomUUID(),"RESERVE",json.valueToTree(firstPayload));
        var secondRequest=new InventoryCommandIntentService.PrepareRequest(UUID.randomUUID(),"RESERVE",json.valueToTree(secondPayload));
        var ready=new CountDownLatch(2);var start=new CountDownLatch(1);
        try(var workers=Executors.newFixedThreadPool(2,Thread.ofVirtual().factory())) {
            var first=workers.submit(()->prepareIntentRacing(firstRequest,ready,start));
            var second=workers.submit(()->prepareIntentRacing(secondRequest,ready,start));
            assertThat(ready.await(10,TimeUnit.SECONDS)).isTrue();start.countDown();
            var attempts=List.of(first.get(15,TimeUnit.SECONDS),second.get(15,TimeUnit.SECONDS));
            assertThat(attempts.stream().filter(attempt->attempt.summary()!=null)).hasSize(1);
            assertThat(attempts.stream().filter(attempt->attempt.failure()==Kind.CONFLICT)).hasSize(1);
        } finally { start.countDown(); }
        assertThat(commandIntents.pending(f.owner,f.org,f.store).items()).hasSize(1);
        assertThat(count("inventory_command_intent")).isEqualTo(1);
        assertThat(snapshot(received).buckets()).isEqualTo(new StockBuckets(5,0,0,0));
    }

    @Test void oneHundredSynchronizedReservationsContendForOneUnitWithoutOverselling() throws Exception {
        var pool=dataSource.unwrap(com.zaxxer.hikari.HikariDataSource.class);
        int databaseCapacity=jdbc.sql("SELECT current_setting('max_connections')::int-current_setting('superuser_reserved_connections')::int-current_setting('reserved_connections')::int")
                .query(Integer.class).single();
        assertThat(pool.getMaximumPoolSize()).isLessThan(databaseCapacity);
        var received=receive(1); var ready=new CountDownLatch(100); var start=new CountDownLatch(1);
        try (var workers=Executors.newFixedThreadPool(100,Thread.ofVirtual().factory())) {
            var results=new ArrayList<java.util.concurrent.Future<Attempt>>();
            for(int index=0;index<100;index++) {
                var request=change(received.positionId(),1);
                results.add(workers.submit(()->{
                    ready.countDown(); if(!start.await(15,TimeUnit.SECONDS)) throw new IllegalStateException("Reservation barrier timed out");
                    return attempt(()->service.reserveStock(f.operator,f.org,f.store,request));
                }));
            }
            assertThat(ready.await(15,TimeUnit.SECONDS)).isTrue(); start.countDown();
            var outcomes=new ArrayList<Attempt>();
            for(var result:results) outcomes.add(result.get(30,TimeUnit.SECONDS));
            assertThat(outcomes.stream().filter(a->a.result!=null).count()).isEqualTo(1);
            assertThat(outcomes.stream().filter(a->a.failure==Kind.INSUFFICIENT_STOCK).count()).isEqualTo(99);
        } finally { start.countDown(); }
        assertThat(snapshot(received).buckets()).isEqualTo(new StockBuckets(1,1,0,0));
        assertThat(count("stock_allocation")).isEqualTo(1);
        assertThat(count("stock_movement")).isEqualTo(2);
        assertThat(count("inventory_outbox_event")).isEqualTo(2);
        reconstruct(received);
    }

    @Test void concurrentFirstReceiptsReuseThePositionCreatedAfterBothInitialReads() throws Exception {
        var reference=f.reference();var ready=new CountDownLatch(2);var start=new CountDownLatch(1);
        try(var workers=Executors.newFixedThreadPool(2)) {
            Callable<com.stockrescue.inventory.domain.StockPosition> create=()->transactions.execute(status->{
                inventory.lockStoreForWrite(f.org,f.store);
                inventory.lockActiveContext(f.org,f.store,reference.locationId(),reference.productId(),reference.lotId());
                assertThat(inventory.positionByIdentity(f.org,f.store,reference.locationId(),reference.lotId())).isEmpty();
                ready.countDown();barrier(start);
                return inventory.createPosition(UUID.randomUUID(),f.org,f.store,reference.locationId(),reference.productId(),reference.lotId());
            });
            var first=workers.submit(create);var second=workers.submit(create);
            assertThat(ready.await(10,TimeUnit.SECONDS)).isTrue();start.countDown();
            var firstPosition=first.get(15,TimeUnit.SECONDS);var secondPosition=second.get(15,TimeUnit.SECONDS);
            assertThat(secondPosition.id()).isEqualTo(firstPosition.id());
            assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.stock_position WHERE org_id=:org AND store_id=:store AND location_id=:location AND lot_id=:lot")
                    .param("org",f.org).param("store",f.store).param("location",reference.locationId()).param("lot",reference.lotId())
                    .query(Long.class).single()).isEqualTo(1);
        } finally { start.countDown(); }
    }

    @Test void aLostSaleResponseReplaysItsOriginalOutcomeAfterLaterCommands() {
        var received=receive(5); var request=change(received.positionId(),1);
        var sold=service.recordSale(f.operator,f.org,f.store,request);
        service.recordSale(f.operator,f.org,f.store,change(received.positionId(),1));
        assertThat(service.recordSale(f.operator,f.org,f.store,request)).isEqualTo(sold);
        assertThat(snapshot(received).buckets().onHand()).isEqualTo(3);
        assertThat(count("stock_movement")).isEqualTo(3);
        assertThat(count("inventory_outbox_event")).isEqualTo(3);
        var changed=new StockChange(request.requestId(),request.positionId(),request.expectedVersion(),2,request.reason(),request.evidenceReference());
        fails(Kind.IDEMPOTENCY_CONFLICT,()->service.recordSale(f.operator,f.org,f.store,changed));
        reconstruct(received);
    }

    @Test void simultaneousRetriesOfTheSameSaleCommitOneLogicalOutcome() throws Exception {
        var received=receive(3);var command=change(received.positionId(),1);
        var results=race(()->service.recordSale(f.operator,f.org,f.store,command),()->service.recordSale(f.operator,f.org,f.store,command));
        assertThat(results).allMatch(result->result.failure==null);
        assertThat(results.getFirst().result).isEqualTo(results.getLast().result);
        assertThat(snapshot(received).buckets().onHand()).isEqualTo(2);
        assertThat(count("stock_movement")).isEqualTo(2);assertThat(count("inventory_outbox_event")).isEqualTo(2);
    }

    @Test void receiptEvidenceIsRequiredBeforeAnyPhysicalUnitsAreRecorded() {
        var valid=receipt(f.reference(),1);
        var missing=new ReceiveGoods(valid.requestId(),valid.position(),1,valid.supplierKey(),valid.documentType()," ",valid.documentLineReference(),valid.physicallyReceivedAt(),valid.reason(),valid.evidenceReference());
        fails(Kind.INVALID_REQUEST,()->service.receiveGoods(f.operator,f.org,f.store,missing));
        var future=new ReceiveGoods(valid.requestId(),valid.position(),1,valid.supplierKey(),valid.documentType(),valid.documentReference(),valid.documentLineReference(),NOW.plusSeconds(1),valid.reason(),valid.evidenceReference());
        fails(Kind.INVALID_REQUEST,()->service.receiveGoods(f.operator,f.org,f.store,future));
        assertThat(count("stock_position")).isZero();assertThat(count("stock_movement")).isZero();assertThat(count("goods_receipt")).isZero();
    }

    @Test void inventoryListsUseTheSameNumberOfDatabaseStatementsForOneOrManyPositions() throws Exception {
        receive(1);
        var statements=new ArrayList<String>();
        // Wrap real pooled connections solely to count prepared SQL, retaining actual PostgreSQL execution.
        doAnswer(call->{
            var connection=(java.sql.Connection)call.callRealMethod();
            return java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{java.sql.Connection.class},(proxy,method,args)->{
                if(method.getName().equals("prepareStatement")) statements.add((String)args[0]);
                try { return method.invoke(connection,args); }
                catch(java.lang.reflect.InvocationTargetException failure) { throw failure.getCause(); }
            });
        }).when(dataSource).getConnection();
        try {
            assertThat(service.positions(f.analyst,f.org,f.store,f.lot,0,100).items()).hasSize(1);
            int single=statements.size();
            for(int index=0;index<10;index++) {
                var location=UUID.randomUUID();
                sql("INSERT INTO stockrescue.storage_location(id,org_id,store_id,zone_id,code,name) VALUES (?,?,?,?,'ROW-"+index+"','Additional shelf')",location,f.org,f.store,f.zone);
                service.receiveGoods(f.owner,f.org,f.store,receipt(new PositionReference(location,f.product,f.lot),1));
            }
            statements.clear();
            assertThat(service.positions(f.analyst,f.org,f.store,f.lot,0,100).items()).hasSize(11);
            assertThat(statements).hasSize(single);
            assertThat(statements.stream().filter(sql->sql.contains("FROM stockrescue.stock_position")).count()).isEqualTo(1);
        } finally { doCallRealMethod().when(dataSource).getConnection(); }
    }

    @Test void parkedDiagnosticsUseTheSameNumberOfDatabaseStatementsForOneOrManyEvents() throws Exception {
        var first=receive(1);
        park(outboxFor(first.positionId(),1));
        var statements=new ArrayList<String>();
        doAnswer(call->{
            var connection=(java.sql.Connection)call.callRealMethod();
            return java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{java.sql.Connection.class},(proxy,method,args)->{
                if(method.getName().equals("prepareStatement")) statements.add((String)args[0]);
                try { return method.invoke(connection,args); }
                catch(java.lang.reflect.InvocationTargetException failure) { throw failure.getCause(); }
            });
        }).when(dataSource).getConnection();
        try {
            assertThat(redriveService.parked(f.owner,f.org,f.store,0,100).items()).hasSize(1);
            int single=statements.size();
            for(int index=0;index<10;index++) {
                var location=UUID.randomUUID();
                sql("INSERT INTO stockrescue.storage_location(id,org_id,store_id,zone_id,code,name) VALUES (?,?,?,?,'PARKED-"+index+"','Parked diagnostics shelf')",
                        location,f.org,f.store,f.zone);
                var received=service.receiveGoods(f.owner,f.org,f.store,receipt(new PositionReference(location,f.product,f.lot),1));
                park(outboxFor(received.positionId(),1));
            }
            statements.clear();
            var page=redriveService.parked(f.owner,f.org,f.store,0,100);
            assertThat(page.items()).hasSize(11);
            assertThat(statements).hasSize(single);
            assertThat(statements.stream().filter(sql->sql.contains("FROM stockrescue.inventory_outbox_delivery d")
                    && sql.contains("ORDER BY d.parked_at,e.id")).count()).isEqualTo(1);
            page.items().forEach(this::redriveAndPublish);
        } finally { doCallRealMethod().when(dataSource).getConnection(); }
    }

    @Test void aNegativeAdjustmentThatExceedsAvailableStockRollsBackItsEntireCommand() {
        var received=receive(1); long before=count("stock_movement");
        fails(Kind.INSUFFICIENT_STOCK,()->service.adjustStock(f.owner,f.org,f.store,change(received.positionId(),-2)));
        assertThat(snapshot(received).buckets()).isEqualTo(new StockBuckets(1,0,0,0));
        assertThat(count("stock_movement")).isEqualTo(before);
        assertThat(count("inventory_command_receipt")).isEqualTo(before);
        assertThat(count("inventory_outbox_event")).isEqualTo(before);
        assertThat(stockAudits()).isEqualTo(before);
    }

    @Test void simultaneousReservationAndQuarantineNeverAllocateTheSameUnit() throws Exception {
        var received=receive(1);
        var outcomes=race(()->service.reserveStock(f.operator,f.org,f.store,change(received.positionId(),1)),
                ()->service.quarantine(f.operator,f.org,f.store,change(received.positionId(),1)));
        assertThat(outcomes.stream().filter(a->a.result!=null).count()).isEqualTo(1);
        assertThat(outcomes.stream().filter(a->a.failure==Kind.INSUFFICIENT_STOCK).count()).isEqualTo(1);
        var buckets=snapshot(received).buckets();
        assertThat(buckets.reserved()+buckets.quarantined()).isEqualTo(1);
        assertThat(buckets.onHand()).isEqualTo(1); assertThat(buckets.available()).isZero();
        reconstruct(received);
    }

    @Test void expiredRecalledAndUnknownLotsCannotBeSoldEvenAfterAnEarlierAllowedReview() {
        var received=receive(3);
        assertThat(safety.evaluate(f.owner,f.org,f.lot,f.store,null,f.location,FoodSafetyEvaluation.Operation.SALE).decision())
                .isEqualTo(FoodSafetyEvaluation.Decision.ALLOWED);
        clock.set(Instant.parse("2027-05-01T12:00:00Z"));
        fails(Kind.LOT_NOT_ELIGIBLE,()->service.recordSale(f.owner,f.org,f.store,change(received.positionId(),1)));
        clock.set(NOW); recordRecall();
        fails(Kind.LOT_NOT_ELIGIBLE,()->service.recordSale(f.owner,f.org,f.store,change(received.positionId(),1)));
        var unknown=UUID.randomUUID();
        sql("INSERT INTO stockrescue.manufacturer_lot(id,org_id,product_id,lot_code) VALUES (?,?,?,'UNKNOWN')",unknown,f.org,f.product);
        var request=receipt(new PositionReference(f.location,f.product,unknown),2);
        var quarantined=service.receiveGoods(f.operator,f.org,f.store,request);
        assertThat(quarantined.buckets()).isEqualTo(new StockBuckets(2,0,2,0));
        fails(Kind.LOT_NOT_ELIGIBLE,()->service.recordSale(f.operator,f.org,f.store,change(quarantined.positionId(),1)));
        fails(Kind.LOT_NOT_ELIGIBLE,()->service.releaseHold(f.operator,f.org,f.store,new AllocationChange(change(quarantined.positionId(),1),quarantined.allocationId())));
        assertThat(count("stock_movement")).isEqualTo(2);
        assertThat(snapshot(received).buckets().onHand()).isEqualTo(3);
    }

    @Test void forgedOrganizationStoreProductLotAndLocationReferencesLeaveNoStockOrReceipt() {
        var received=receive(2); long before=count("stock_movement");
        assertThatThrownBy(()->service.snapshot(f.foreign,f.org,f.store,received.positionId())).isInstanceOf(OrganizationUnavailableException.class);
        assertThatThrownBy(()->service.reserveStock(f.owner,f.org,f.otherStore,change(received.positionId(),1))).isInstanceOf(OrganizationUnavailableException.class);
        for(var ref:List.of(new PositionReference(f.otherLocation,f.product,f.lot),new PositionReference(f.location,UUID.randomUUID(),f.lot),
                new PositionReference(f.location,f.product,UUID.randomUUID()))) {
            assertThatThrownBy(()->service.receiveGoods(f.owner,f.org,f.store,receipt(ref,1))).isInstanceOf(OrganizationUnavailableException.class);
        }
        assertThatThrownBy(()->service.receiveGoods(f.owner,f.otherOrg,f.store,receipt(f.reference(),1))).isInstanceOf(OrganizationUnavailableException.class);
        assertThat(count("stock_movement")).isEqualTo(before);
        assertThat(count("goods_receipt")).isEqualTo(1); assertThat(count("stock_position")).isEqualTo(1);
        assertThat(count("inventory_outbox_event")).isEqualTo(before);
    }

    @Test void aPhysicalDeliveryCannotBePostedAgainUnderAnotherRequestOrActor() {
        var command=receipt(f.reference(),2);
        var received=service.receiveGoods(f.owner,f.org,f.store,command);
        assertThat(service.receiveGoods(f.owner,f.org,f.store,command)).isEqualTo(received);
        var duplicate=new ReceiveGoods(UUID.randomUUID(),command.position(),command.quantity(),command.supplierKey(),command.documentType(),
                command.documentReference(),command.documentLineReference(),command.physicallyReceivedAt(),command.reason(),command.evidenceReference());
        fails(Kind.DOCUMENT_ALREADY_RECEIVED,()->service.receiveGoods(f.operator,f.org,f.store,duplicate));
        assertThat(count("stock_movement")).isEqualTo(1); assertThat(count("goods_receipt")).isEqualTo(1);
        assertThat(count("inventory_command_receipt")).isEqualTo(1); assertThat(count("inventory_outbox_event")).isEqualTo(1);
        assertThat(snapshot(received).buckets().onHand()).isEqualTo(2);
    }

    @Test void multiLineReceiptPostsOneDocumentAndMovementAndReplaysCanonicalLines() {
        UUID unknownLot=UUID.randomUUID();
        sql("INSERT INTO stockrescue.manufacturer_lot(id,org_id,product_id,lot_code) VALUES (?,?,?,'UNKNOWN')",unknownLot,f.org,f.product);
        var unknown=new PositionReference(f.location,f.product,unknownLot);
        var requestId=UUID.randomUUID();
        var request=receiptDocument(requestId,"DELIVERY-MULTI-1",List.of(
                receiptDocumentLine("line-d",unknown,1,0),receiptDocumentLine("line-c",unknown,4,0),
                receiptDocumentLine("line-b",f.reference(),3,0),
                receiptDocumentLine("line-a",f.reference(),2,0)));
        var created=service.receiveGoodsDocument(f.owner,f.org,f.store,request);

        assertThat(created.created()).isTrue();
        assertThat(service.receiptDocumentOutcome(f.owner,f.org,f.store,requestId)).isEqualTo(created.result());
        assertThatThrownBy(()->service.commandOutcome(f.owner,f.org,f.store,InventoryOperation.RECEIVE,requestId))
                .isInstanceOf(OrganizationUnavailableException.class);
        assertThat(created.result().lines()).extracting(ReceiptDocumentLineResult::documentLineReference)
                .containsExactly("line-a","line-b","line-c","line-d");
        assertThat(created.result().lines()).extracting(ReceiptDocumentLineResult::quantity).containsExactly(2L,3L,4L,1L);
        assertThat(created.result().lines()).filteredOn(line->line.documentLineReference().equals("line-a"))
                .singleElement().satisfies(line->{assertThat(line.buckets()).isEqualTo(new StockBuckets(5,0,0,0));assertThat(line.available()).isEqualTo(5);assertThat(line.version()).isEqualTo(1);});
        assertThat(created.result().lines()).filteredOn(line->line.documentLineReference().equals("line-b"))
                .singleElement().satisfies(line->{assertThat(line.buckets()).isEqualTo(new StockBuckets(5,0,0,0));assertThat(line.available()).isEqualTo(5);assertThat(line.version()).isEqualTo(1);});
        var quarantined=created.result().lines().stream().filter(line->line.documentLineReference().equals("line-c")).findFirst().orElseThrow();
        assertThat(quarantined.buckets()).isEqualTo(new StockBuckets(5,0,5,0));
        assertThat(quarantined.available()).isZero();assertThat(quarantined.allocationId()).isNotNull();
        var alsoQuarantined=created.result().lines().stream().filter(line->line.documentLineReference().equals("line-d")).findFirst().orElseThrow();
        assertThat(alsoQuarantined.allocationId()).isEqualTo(quarantined.allocationId());
        assertThat(effects()).containsExactly(1L,4L,1L,2L,2L,1L,2L,2L);

        var reordered=receiptDocument(requestId,"DELIVERY-MULTI-1",request.lines().reversed());
        var replay=service.receiveGoodsDocument(f.owner,f.org,f.store,reordered);
        assertThat(replay.created()).isFalse();assertThat(replay.result()).isEqualTo(created.result());
        fails(Kind.IDEMPOTENCY_CONFLICT,()->service.receiveGoodsDocument(f.owner,f.org,f.store,
                receiptDocument(requestId,"DELIVERY-MULTI-1",List.of(receiptDocumentLine("line-a",f.reference(),99,0),
                        receiptDocumentLine("line-b",f.reference(),3,0),receiptDocumentLine("line-c",unknown,4,0),
                        receiptDocumentLine("line-d",unknown,1,0)))));
        fails(Kind.IDEMPOTENCY_CONFLICT,()->service.receiveGoodsDocument(f.owner,f.org,f.store,
                receiptDocument(requestId,"DELIVERY-MULTI-1",List.of(receiptDocumentLine("line-a",f.reference(),2,0),
                        receiptDocumentLine("line-b-changed",f.reference(),3,0),receiptDocumentLine("line-c",unknown,4,0),
                        receiptDocumentLine("line-d",unknown,1,0)))));
        fails(Kind.DOCUMENT_ALREADY_RECEIVED,()->service.receiveGoodsDocument(f.operator,f.org,f.store,
                receiptDocument(UUID.randomUUID(),"DELIVERY-MULTI-1",request.lines())));

        assertThat(count("goods_receipt")).isEqualTo(1);assertThat(count("goods_receipt_line")).isEqualTo(4);
        assertThat(count("stock_movement")).isEqualTo(1);assertThat(count("stock_movement_line")).isEqualTo(2);
        assertThat(count("inventory_command_receipt")).isEqualTo(1);assertThat(count("inventory_outbox_event")).isEqualTo(2);
        assertThat(stockAudits()).isEqualTo(2);
        assertThat(jdbc.sql("SELECT sum(quantity) FROM stockrescue.goods_receipt_line WHERE receipt_id=:receipt AND position_id=:position")
                .param("receipt",created.result().receiptId()).param("position",created.result().lines().getFirst().positionId())
                .query(Long.class).single()).isEqualTo(5L);
        created.result().lines().stream().map(ReceiptDocumentLineResult::positionId).distinct().forEach(this::reconstructPosition);
        var firstLine=created.result().lines().stream().filter(line->line.documentLineReference().equals("line-a")).findFirst().orElseThrow();
        var secondDocument=service.receiveGoodsDocument(f.owner,f.org,f.store,receiptDocument(UUID.randomUUID(),"DELIVERY-MULTI-2",
                List.of(receiptDocumentLine("line-a",f.reference(),1,firstLine.version()))));
        var secondLine=secondDocument.result().lines().getFirst();
        assertThat(secondDocument.created()).isTrue();assertThat(secondLine.version()).isEqualTo(firstLine.version()+1);
        var events=new ArrayList<>(created.result().lines().stream().map(line->Map.entry(line.positionId(),line.version())).distinct()
                .map(entry->outboxFor(entry.getKey(),entry.getValue())).toList());
        events.add(outboxFor(secondLine.positionId(),secondLine.version()));
        var highestVersionByPosition=new java.util.HashMap<UUID,Long>();
        for(var event:events) highestVersionByPosition.merge(event.positionId(),event.aggregateVersion(),Math::max);
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
            relay.dispatchOnce();
            for(var event:events) {
                assertThat(publishedAt(event.id())).isNotNull();assertThat(inboxCount(event.id())).isEqualTo(1);
                assertThat(feedCount(event.id())).isEqualTo(1);
            }
            for(var position:highestVersionByPosition.entrySet())
                assertThat(projectionVersion(position.getKey())).isEqualTo(position.getValue());
        });
        assertThat(publishedAt(outboxFor(firstLine.positionId(),firstLine.version()).id()))
                .isBeforeOrEqualTo(publishedAt(outboxFor(secondLine.positionId(),secondLine.version()).id()));
    }

    @Test void databaseRejectsSupplierLinesThatDoNotReconcileWithTheirMovement() {
        var received=service.receiveGoodsDocument(f.owner,f.org,f.store,receiptDocument(UUID.randomUUID(),"DELIVERY-DB-RECONCILE",
                List.of(receiptDocumentLine("source-line",f.reference(),2,0))));
        var line=received.result().lines().getFirst();
        assertThatThrownBy(()->transactions.executeWithoutResult(status->jdbc.sql("""
                INSERT INTO stockrescue.goods_receipt_line
                    (org_id,store_id,receipt_id,movement_id,position_id,document_line_reference,quantity,disposition)
                VALUES (:org,:store,:receipt,:movement,:position,'tampered-extra-line',1,'AVAILABLE')
                """).param("org",f.org).param("store",f.store).param("receipt",received.result().receiptId())
                .param("movement",received.result().movementId()).param("position",line.positionId()).update()))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(count("goods_receipt_line")).isEqualTo(1);
        assertThat(count("stock_movement_line")).isEqualTo(1);
        assertThat(service.snapshot(f.owner,f.org,f.store,line.positionId()).buckets()).isEqualTo(new StockBuckets(2,0,0,0));
    }

    @Test void receiptReplayRestoresLineQuantitiesFromImmutableSourceEvidence() {
        var request=receiptDocument(UUID.randomUUID(),"DELIVERY-LEGACY-OUTCOME",List.of(
                receiptDocumentLine("source-a",f.reference(),2,0),receiptDocumentLine("source-b",f.reference(),3,0)));
        var created=service.receiveGoodsDocument(f.owner,f.org,f.store,request);
        transactions.executeWithoutResult(status->{
            jdbc.sql("ALTER TABLE stockrescue.inventory_command_receipt DISABLE TRIGGER inventory_command_receipt_immutable").update();
            try {
                jdbc.sql("""
                        UPDATE stockrescue.inventory_command_receipt
                        SET outcome=jsonb_set(outcome,'{lines}',
                            (SELECT jsonb_agg(line-'quantity') FROM jsonb_array_elements(outcome->'lines') AS source(line)),true)
                        WHERE org_id=:org AND store_id=:store AND request_id=:request AND operation='RECEIVE'
                        """).param("org",f.org).param("store",f.store).param("request",request.requestId()).update();
            } finally {
                jdbc.sql("ALTER TABLE stockrescue.inventory_command_receipt ENABLE TRIGGER inventory_command_receipt_immutable").update();
            }
        });

        var replay=service.receiveGoodsDocument(f.owner,f.org,f.store,request);
        assertThat(replay.created()).isFalse();
        assertThat(replay.result()).isEqualTo(created.result());
        assertThat(service.receiptDocumentOutcome(f.owner,f.org,f.store,request.requestId())).isEqualTo(created.result());
    }

    @Test void invalidOrStaleReceiptLineRollsBackEveryDocumentWrite() {
        var duplicateReference=receiptDocument(UUID.randomUUID(),"DELIVERY-DUP-LINE",List.of(
                receiptDocumentLine("same",f.reference(),1,0),receiptDocumentLine("same",new PositionReference(f.secondLocation,f.product,f.lot),1,0)));
        fails(Kind.INVALID_REQUEST,()->service.receiveGoodsDocument(f.owner,f.org,f.store,duplicateReference));
        fails(Kind.INVALID_REQUEST,()->service.receiveGoodsDocument(f.owner,f.org,f.store,
                receiptDocument(UUID.randomUUID(),"DELIVERY-EMPTY",List.of())));
        var beforeMismatchedVersions=effects();
        fails(Kind.CONFLICT,()->service.receiveGoodsDocument(f.owner,f.org,f.store,
                receiptDocument(UUID.randomUUID(),"DELIVERY-MIXED-VERSIONS",List.of(
                        receiptDocumentLine("first",f.reference(),1,0),receiptDocumentLine("second",f.reference(),1,1)))));
        assertThat(effects()).containsExactlyElementsOf(beforeMismatchedVersions);
        assertThat(inventory.positionByIdentity(f.org,f.store,f.location,f.lot)).isEmpty();
        var oversized=java.util.stream.IntStream.range(0,InventoryService.MAX_RECEIPT_DOCUMENT_LINES+1)
                .mapToObj(index->receiptDocumentLine("line-"+index,f.reference(),1,0)).toList();
        fails(Kind.INVALID_REQUEST,()->service.receiveGoodsDocument(f.owner,f.org,f.store,
                receiptDocument(UUID.randomUUID(),"DELIVERY-OVERSIZED",oversized)));

        var existing=service.receiveGoods(f.owner,f.org,f.store,receipt(f.reference(),1));
        var other=service.receiveGoods(f.owner,f.org,f.store,receipt(new PositionReference(f.secondLocation,f.product,f.lot),1));
        var before=effects();
        var fresh=f.secondEligibleReference();
        var overflow=receiptDocument(UUID.randomUUID(),"DELIVERY-OVERFLOW",List.of(
                receiptDocumentLine("line-a",fresh,2,0),receiptDocumentLine("line-b",f.reference(),Long.MAX_VALUE,existing.positionVersion()),
                receiptDocumentLine("line-z",f.reference(),1,existing.positionVersion())));
        fails(Kind.INVALID_REQUEST,()->service.receiveGoodsDocument(f.owner,f.org,f.store,overflow));
        assertThat(effects()).containsExactlyElementsOf(before);
        assertThat(inventory.positionByIdentity(f.org,f.store,fresh.locationId(),fresh.lotId())).isEmpty();
        assertThat(snapshot(existing).buckets()).isEqualTo(new StockBuckets(1,0,0,0));
        assertThat(snapshot(other).buckets()).isEqualTo(new StockBuckets(1,0,0,0));
    }

    @Test void staleVersionInAnyReceiptLineLeavesNewPositionsAndDocumentEvidenceUnchanged() {
        var existing=service.receiveGoods(f.owner,f.org,f.store,receipt(f.reference(),1));
        var before=effects();
        var fresh=new PositionReference(f.secondLocation,f.product,f.lot);
        var request=receiptDocument(UUID.randomUUID(),"DELIVERY-STALE-LINE",List.of(
                receiptDocumentLine("line-a",fresh,2,0),receiptDocumentLine("line-z",f.reference(),1,0)));

        fails(Kind.CONFLICT,()->service.receiveGoodsDocument(f.owner,f.org,f.store,request));

        assertThat(effects()).containsExactlyElementsOf(before);
        assertThat(inventory.positionByIdentity(f.org,f.store,fresh.locationId(),fresh.lotId())).isEmpty();
        assertThat(snapshot(existing).buckets()).isEqualTo(new StockBuckets(1,0,0,0));
    }

    @Test void receiptDocumentRequiresCurrentPermissionAndMatchingActiveTenantStoreContexts() {
        var before=effects();
        assertThatThrownBy(()->service.receiveGoodsDocument(f.analyst,f.org,f.store,scopedReceipt(UUID.randomUUID(),f.reference())))
                .isInstanceOf(AccessDeniedException.class);
        for(var reference:List.of(new PositionReference(f.otherLocation,f.product,f.lot),
                new PositionReference(f.location,UUID.randomUUID(),f.lot),new PositionReference(f.location,f.product,UUID.randomUUID()))) {
            assertThatThrownBy(()->service.receiveGoodsDocument(f.owner,f.org,f.store,
                    scopedReceipt(UUID.randomUUID(),reference))).isInstanceOf(OrganizationUnavailableException.class);
        }
        assertThatThrownBy(()->service.receiveGoodsDocument(f.owner,f.org,f.otherStore,
                scopedReceipt(UUID.randomUUID(),f.reference()))).isInstanceOf(OrganizationUnavailableException.class);
        assertThatThrownBy(()->service.receiveGoodsDocument(f.owner,f.otherOrg,f.store,
                scopedReceipt(UUID.randomUUID(),f.reference()))).isInstanceOf(OrganizationUnavailableException.class);
        assertThat(effects()).containsExactlyElementsOf(before);

        storeService.archive(f.owner,f.org,f.otherStore,0,"Store permanently closed");
        assertThatThrownBy(()->service.receiveGoodsDocument(f.owner,f.org,f.otherStore,
                scopedReceipt(UUID.randomUUID(),new PositionReference(f.otherLocation,f.product,f.lot))))
                .isInstanceOf(OrganizationUnavailableException.class);
        assertThat(effects()).containsExactlyElementsOf(before);
    }

    @Test void concurrentReceiptDocumentsCannotPostTheSameSupplierDocumentTwice() throws Exception {
        var secondReference=f.secondEligibleReference();
        var lines=List.of(receiptDocumentLine("line-a",f.reference(),2,0),
                receiptDocumentLine("line-b",secondReference,3,0));
        var request=receiptDocument(UUID.randomUUID(),"DELIVERY-CONCURRENT",lines);
        var second=receiptDocument(UUID.randomUUID(),"DELIVERY-CONCURRENT",request.lines());
        var ready=new CountDownLatch(2);var start=new CountDownLatch(1);
        try(var workers=Executors.newFixedThreadPool(2)) {
            var first=workers.submit(()->receiveDocumentRacing(f.owner,request,ready,start));
            var duplicate=workers.submit(()->receiveDocumentRacing(f.operator,second,ready,start));
            assertThat(ready.await(10,TimeUnit.SECONDS)).isTrue();start.countDown();
            var outcomes=List.of(first.get(20,TimeUnit.SECONDS),duplicate.get(20,TimeUnit.SECONDS));
            assertThat(outcomes.stream().filter(outcome->outcome.submission()!=null && outcome.submission().created()).count()).isEqualTo(1);
            assertThat(outcomes.stream().filter(outcome->outcome.failure()==Kind.DOCUMENT_ALREADY_RECEIVED).count()).isEqualTo(1);
        } finally { start.countDown(); }
        assertThat(count("goods_receipt")).isEqualTo(1);assertThat(count("goods_receipt_line")).isEqualTo(2);
        assertThat(count("stock_movement")).isEqualTo(1);assertThat(count("stock_movement_line")).isEqualTo(2);
        assertThat(count("inventory_command_receipt")).isEqualTo(1);assertThat(count("inventory_outbox_event")).isEqualTo(2);
        var positions=service.positions(f.owner,f.org,f.store,null,0,100).items();
        assertThat(positions).hasSize(2);
        assertThat(positions).extracting(position->position.buckets().onHand()).containsExactlyInAnyOrder(2L,3L);
        positions.forEach(position->reconstructPosition(position.id()));
    }

    @Test void receiptAndReservationWithOneExpectedVersionCannotBothAdvanceThePosition() throws Exception {
        var initial=service.receiveGoods(f.owner,f.org,f.store,receipt(f.reference(),3));
        var secondReference=f.secondEligibleReference();
        var document=receiptDocument(UUID.randomUUID(),"DELIVERY-RESERVATION-RACE",List.of(
                receiptDocumentLine("line-a",f.reference(),2,initial.positionVersion()),
                receiptDocumentLine("line-b",secondReference,4,0)));
        var reservation=new StockChange(UUID.randomUUID(),initial.positionId(),initial.positionVersion(),1,"Reserve counted stock","operator-record");
        var receiptCreated=new AtomicBoolean();
        var ready=new CountDownLatch(2);var start=new CountDownLatch(1);
        try(var workers=Executors.newFixedThreadPool(2)) {
            var receipt=workers.submit(()->receiveDocumentRacing(f.owner,document,ready,start));
            var reserve=workers.submit(()->{
                ready.countDown();barrier(start);
                return attempt(()->service.reserveStock(f.operator,f.org,f.store,reservation));
            });
            assertThat(ready.await(10,TimeUnit.SECONDS)).isTrue();start.countDown();
            var receiptOutcome=receipt.get(20,TimeUnit.SECONDS);var reserveOutcome=reserve.get(20,TimeUnit.SECONDS);
            receiptCreated.set(receiptOutcome.submission()!=null && receiptOutcome.submission().created());
            long successes=(receiptOutcome.submission()!=null && receiptOutcome.submission().created()?1:0)+(reserveOutcome.result()!=null?1:0);
            assertThat(successes).isEqualTo(1);
            assertThat((receiptOutcome.failure()==Kind.CONFLICT?1:0)+(reserveOutcome.failure()==Kind.CONFLICT?1:0)).isEqualTo(1);
        } finally { start.countDown(); }
        var position=snapshot(initial);
        assertThat(position.version()).isEqualTo(2);
        if(receiptCreated.get()) {
            assertThat(position.buckets()).isEqualTo(new StockBuckets(5,0,0,0));
            assertThat(inventory.positionByIdentity(f.org,f.store,secondReference.locationId(),secondReference.lotId())).isPresent();
            assertThat(count("goods_receipt_line")).isEqualTo(3);
            assertThat(count("stock_movement_line")).isEqualTo(3);
        } else {
            assertThat(position.buckets()).isEqualTo(new StockBuckets(3,1,0,0));
            assertThat(inventory.positionByIdentity(f.org,f.store,secondReference.locationId(),secondReference.lotId())).isEmpty();
            assertThat(count("goods_receipt_line")).isEqualTo(1);
            assertThat(count("stock_movement_line")).isEqualTo(2);
        }
        reconstructPosition(position.id());
    }

    @Test void multiLineReceiptAndStoreReconciliationSerializeWithoutPartialEvidence() throws Exception {
        var second=new PositionReference(f.secondLocation,f.product,f.lot);
        var document=receiptDocument(UUID.randomUUID(),"DELIVERY-RECONCILIATION-RACE",List.of(
                receiptDocumentLine("line-a",f.reference(),2,0),receiptDocumentLine("line-b",second,3,0)));
        var ready=new CountDownLatch(2);var start=new CountDownLatch(1);
        try(var workers=Executors.newFixedThreadPool(2)) {
            var receipt=workers.submit(()->receiveDocumentRacing(f.owner,document,ready,start));
            var reconcile=workers.submit(()->{
                ready.countDown();barrier(start);
                return withCorrelation(()->reconciliation.reconcile(f.owner,f.org,f.store));
            });
            assertThat(ready.await(10,TimeUnit.SECONDS)).isTrue();start.countDown();
            var outcome=receipt.get(20,TimeUnit.SECONDS);var run=reconcile.get(20,TimeUnit.SECONDS);
            assertThat(outcome.failure()).isNull();assertThat(outcome.submission().created()).isTrue();
            assertThat(run.checkedPositions()).isIn(0,2);
            assertThat(count("goods_receipt")).isEqualTo(1);assertThat(count("goods_receipt_line")).isEqualTo(2);
            assertThat(count("stock_movement")).isEqualTo(1);assertThat(count("stock_movement_line")).isEqualTo(2);
            assertThat(count("inventory_outbox_event")).isEqualTo(2);assertThat(count("inventory_reconciliation_run")).isEqualTo(1);
            outcome.submission().result().lines().forEach(line->reconstructPosition(line.positionId()));
        } finally { start.countDown(); }
    }

    @Test void reservationOwnershipPartialReleaseAndDoubleReleaseRemainDistinctFromQuarantine() {
        var received=receive(4);
        var reserved=service.reserveStock(f.operator,f.org,f.store,change(received.positionId(),2));
        var quarantined=service.quarantine(f.operator,f.org,f.store,change(received.positionId(),2));
        var release=new AllocationChange(change(received.positionId(),1),reserved.allocationId());
        assertThatThrownBy(()->service.releaseReservation(f.peer,f.org,f.store,release)).isInstanceOf(AccessDeniedException.class);
        var released=service.releaseReservation(f.operator,f.org,f.store,release);
        assertThat(service.releaseReservation(f.operator,f.org,f.store,release)).isEqualTo(released);
        service.releaseReservation(f.manager,f.org,f.store,new AllocationChange(change(received.positionId(),1),reserved.allocationId()));
        fails(Kind.ALLOCATION_UNAVAILABLE,()->service.releaseReservation(f.operator,f.org,f.store,new AllocationChange(change(received.positionId(),1),reserved.allocationId())));
        fails(Kind.ALLOCATION_UNAVAILABLE,()->service.releaseReservation(f.operator,f.org,f.store,new AllocationChange(change(received.positionId(),1),quarantined.allocationId())));
        assertThat(snapshot(received).buckets()).isEqualTo(new StockBuckets(4,0,2,0));
        reconstruct(received);
    }

    @Test void operatorsReleaseOnlyTheirOwnHoldsWhileManagersCanReleaseOtherUsersHolds() {
        var received=receive(6);
        var operatorHold=service.hold(f.operator,f.org,f.store,change(received.positionId(),2));
        var peerHold=service.hold(f.peer,f.org,f.store,change(received.positionId(),1));
        long movementsBeforeRelease=count("stock_movement");

        assertThatThrownBy(()->service.releaseHold(f.peer,f.org,f.store,
                new AllocationChange(change(received.positionId(),1),operatorHold.allocationId())))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->service.releaseHold(f.operator,f.org,f.store,
                new AllocationChange(change(received.positionId(),1),peerHold.allocationId())))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(service.releaseHold(f.manager,f.org,f.store,
                new AllocationChange(change(received.positionId(),1),peerHold.allocationId())).buckets())
                .isEqualTo(new StockBuckets(6,0,0,2));
        assertThat(service.releaseHold(f.operator,f.org,f.store,
                new AllocationChange(change(received.positionId(),2),operatorHold.allocationId())).buckets())
                .isEqualTo(new StockBuckets(6,0,0,0));

        assertThat(count("stock_movement")).isEqualTo(movementsBeforeRelease+2);
        reconstruct(received);
    }

    @Test void aRealisticCommandHistoryReconstructsPhysicalUnitsAndAllAllocationBuckets() {
        var received=receive(10);
        var reserved=service.reserveStock(f.operator,f.org,f.store,change(received.positionId(),3));
        var quarantine=service.quarantine(f.operator,f.org,f.store,change(received.positionId(),2));
        var held=service.hold(f.operator,f.org,f.store,change(received.positionId(),1));
        service.releaseReservation(f.operator,f.org,f.store,new AllocationChange(change(received.positionId(),1),reserved.allocationId()));
        service.writeOff(f.manager,f.org,f.store,new AllocationChange(change(received.positionId(),1),quarantine.allocationId()));
        service.releaseHold(f.operator,f.org,f.store,new AllocationChange(change(received.positionId(),1),held.allocationId()));
        service.recordSale(f.operator,f.org,f.store,change(received.positionId(),2));
        service.adjustStock(f.manager,f.org,f.store,change(received.positionId(),2));
        service.adjustStock(f.manager,f.org,f.store,change(received.positionId(),-1));
        service.writeOff(f.manager,f.org,f.store,new AllocationChange(change(received.positionId(),1),reserved.allocationId()));
        assertThat(snapshot(received).buckets()).isEqualTo(new StockBuckets(7,1,1,0));
        assertThat(snapshot(received).version()).isEqualTo(11);
        assertThat(stockAudits()).isEqualTo(11); assertThat(count("inventory_outbox_event")).isEqualTo(11);
        reconstruct(received);
        var first=service.history(f.analyst,f.org,f.store,received.positionId(),0,3);
        assertThat(first.hasMore()).isTrue(); assertThat(first.items()).hasSize(3);
        assertThat(service.history(f.analyst,f.org,f.store,received.positionId(),3,100).items()).hasSize(8);
        assertThat(service.positions(f.analyst,f.org,f.store,f.lot,0,100).items()).hasSize(1);
        assertThat(reconciliation.reconcile(f.owner,f.org,f.store).severity()).isEqualTo("CLEAN");
    }

    @Test void additionalPhysicalUnitsOnABlockedLotAreQuarantinedAndCanBeWrittenOff() {
        var received=receive(2); recordRecall();
        var adjusted=service.adjustStock(f.manager,f.org,f.store,change(received.positionId(),3));
        assertThat(adjusted.buckets()).isEqualTo(new StockBuckets(5,0,3,0));
        service.writeOff(f.manager,f.org,f.store,new AllocationChange(change(received.positionId(),3),adjusted.allocationId()));
        assertThat(snapshot(received).buckets()).isEqualTo(new StockBuckets(2,0,0,0));
        fails(Kind.LOT_NOT_ELIGIBLE,()->service.recordSale(f.owner,f.org,f.store,change(received.positionId(),1)));
        reconstruct(received);
    }

    @Test void staleVersionsInvalidAmountsAndOverflowDoNotCreateCommandEvidence() {
        var received=receive(Long.MAX_VALUE); var initial=snapshot(received);
        fails(Kind.CONFLICT,()->service.adjustStock(f.owner,f.org,f.store,change(received.positionId(),1)));
        fails(Kind.INVALID_REQUEST,()->service.reserveStock(f.owner,f.org,f.store,change(received.positionId(),Long.MIN_VALUE)));
        fails(Kind.INVALID_REQUEST,()->service.recordSale(f.owner,f.org,f.store,change(received.positionId(),0)));
        var stale=new StockChange(UUID.randomUUID(),received.positionId(),0L,1,"Stale review","count-sheet");
        fails(Kind.CONFLICT,()->service.recordSale(f.owner,f.org,f.store,stale));
        assertThat(snapshot(received)).isEqualTo(initial); assertThat(count("stock_movement")).isEqualTo(1);
    }

    @Test void ordinaryWritesFailClosedForAFrozenPositionWhileAnotherPositionRemainsUsable() {
        var received=receive(2);
        transactions.executeWithoutResult(status->{
            access.requireStore(f.owner,f.org,f.store,StoreAction.RECONCILE_INVENTORY,true);
            var command=new CommandReceipt(UUID.randomUUID(),f.org,f.store,f.owner,f.ownerMember,InventoryOperation.RECONCILE,UUID.randomUUID(),new byte[32],"{}");
            inventory.recordCommand(command);var movement=UUID.randomUUID();inventory.recordMovement(movement,command,"Investigate discrepancy","reconciliation-run");
            inventory.postLine(f.org,f.store,movement,received.positionId(),received.positionVersion(),new StockBuckets.Delta(0,0,0,0),com.stockrescue.inventory.domain.StockPosition.Trust.FROZEN);
        });
        fails(Kind.POSITION_FROZEN,()->service.recordSale(f.owner,f.org,f.store,change(received.positionId(),1)));
        var second=service.receiveGoods(f.owner,f.org,f.otherStore,receipt(new PositionReference(f.otherLocation,f.product,f.lot),1));
        assertThat(service.recordSale(f.owner,f.org,f.otherStore,change(second.positionId(),1)).buckets().onHand()).isZero();
    }

    @Test void cleanReconciliationRebuildsEveryPositionFromMovementAndAllocationEvidence() {
        var received=receive(5);
        var reserved=service.reserveStock(f.operator,f.org,f.store,change(received.positionId(),2));
        service.releaseReservation(f.operator,f.org,f.store,new AllocationChange(change(received.positionId(),1),reserved.allocationId()));
        var run=reconciliation.reconcile(f.owner,f.org,f.store);
        assertThat(run.severity()).isEqualTo("CLEAN");
        assertThat(run.checkedPositions()).isEqualTo(1);
        var result=reconciliation.findings(f.analyst,f.org,f.store,run.id(),0,10);
        assertThat(result.hasMore()).isFalse();
        assertThat(result.items()).singleElement().satisfies(finding->{
            assertThat(finding.severity()).isEqualTo("CLEAN");
            assertThat(finding.code()).isEqualTo("BALANCES_MATCH");
            assertThat(finding.positionVersion()).isEqualTo(snapshot(received).version());
        });
        assertThatThrownBy(()->reconciliation.findings(f.owner,f.org,f.otherStore,run.id(),0,10))
                .isInstanceOf(OrganizationUnavailableException.class);
        assertThatThrownBy(()->reconciliation.runs(f.foreign,f.otherOrg,f.store,0,10))
                .isInstanceOf(OrganizationUnavailableException.class);
        var secondRun=reconciliation.reconcile(f.owner,f.org,f.store);
        assertThat(secondRun.severity()).isEqualTo("CLEAN");
        var firstPage=reconciliation.runs(f.analyst,f.org,f.store,0,1);
        assertThat(firstPage.items()).hasSize(1);
        assertThat(firstPage.hasMore()).isTrue();
    }

    @Test void anUninitializedPositionIsWarnedAboutInsteadOfReportedAsVerifiedZero() {
        UUID position=UUID.randomUUID();
        transactions.executeWithoutResult(status->inventory.createPosition(position,f.org,f.store,f.location,f.product,f.lot));
        var run=reconciliation.reconcile(f.owner,f.org,f.store);
        assertThat(run.severity()).isEqualTo("WARN");
        assertThat(reconciliation.findings(f.analyst,f.org,f.store,run.id(),0,10).items())
                .singleElement().satisfies(finding->{
                    assertThat(finding.code()).isEqualTo("POSITION_NOT_INITIALIZED");
                    assertThat(finding.severity()).isEqualTo("WARN");
                    assertThat(finding.positionVersion()).isZero();
                });
    }

    @Test void criticalProjectionMismatchFreezesOnlyItsPositionAndKeepsTheOtherPositionWritable() {
        var damaged=receive(2);
        var unaffected=service.receiveGoods(f.owner,f.org,f.store,receipt(new PositionReference(f.secondLocation,f.product,f.lot),2));
        corruptProjection(damaged.positionId(),"on_hand",3);
        var run=reconciliation.reconcile(f.owner,f.org,f.store);
        assertThat(run.severity()).isEqualTo("CRITICAL");
        var findings=reconciliation.findings(f.analyst,f.org,f.store,run.id(),0,10).items();
        assertThat(findings).filteredOn(finding->finding.severity().equals("CRITICAL")).singleElement()
                .satisfies(finding->assertThat(finding.code()).isEqualTo("PROJECTION_MISMATCH"));
        var frozen=snapshot(damaged);
        assertThat(frozen.trust()).isEqualTo(com.stockrescue.inventory.domain.StockPosition.Trust.FROZEN);
        fails(Kind.POSITION_FROZEN,()->service.recordSale(f.owner,f.org,f.store,change(damaged.positionId(),1)));
        assertThatThrownBy(()->transactions.executeWithoutResult(status->{
            var command=new CommandReceipt(UUID.randomUUID(),f.org,f.store,f.owner,f.ownerMember,InventoryOperation.ADJUST,UUID.randomUUID(),new byte[32],"{}");
            inventory.recordCommand(command);var movement=UUID.randomUUID();inventory.recordMovement(movement,command,"Attempt ordinary database write","direct-command");
            inventory.postLine(f.org,f.store,movement,damaged.positionId(),frozen.version(),new StockBuckets.Delta(0,0,0,0),
                    com.stockrescue.inventory.domain.StockPosition.Trust.UNVERIFIED);
        })).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(service.recordSale(f.owner,f.org,f.store,change(unaffected.positionId(),1)).buckets().onHand()).isEqualTo(1);
    }

    @Test void anAuditedProjectionRebuildRestoresAQuarantinedHoldCounterWithoutEditingPriorHistory() {
        var received=receive(4);
        var held=service.hold(f.operator,f.org,f.store,change(received.positionId(),1));
        var originalHistory=service.history(f.analyst,f.org,f.store,received.positionId(),0,100).items();
        assertThat(reconciliation.reconcile(f.manager,f.org,f.store).severity()).isEqualTo("CLEAN");
        corruptProjection(received.positionId(),"other_blocked",0);
        var critical=reconciliation.reconcile(f.owner,f.org,f.store);
        assertThat(critical.severity()).isEqualTo("CRITICAL");
        assertThat(reconciliation.findings(f.analyst,f.org,f.store,critical.id(),0,10).items())
                .anySatisfy(finding->assertThat(finding.code()).isEqualTo("PROJECTION_MISMATCH"));
        var frozen=snapshot(received);
        var request=new InventoryReconciliationService.RepairRequest(UUID.randomUUID(),critical.id(),received.positionId(),
                frozen.version(),"Verified the hold projection against allocation history","inventory-count:hold-review");
        assertThatThrownBy(()->reconciliation.remediateProjection(f.manager,f.org,f.store,request)).isInstanceOf(AccessDeniedException.class);
        var repaired=reconciliation.remediateProjection(f.owner,f.org,f.store,request);
        assertThat(repaired.buckets()).isEqualTo(new StockBuckets(4,0,0,1));
        assertThat(repaired.positionVersion()).isEqualTo(frozen.version()+1);
        long afterFirstRepair=count("stock_movement");
        assertThat(reconciliation.remediateProjection(f.owner,f.org,f.store,request)).isEqualTo(repaired);
        assertThat(count("stock_movement")).isEqualTo(afterFirstRepair);
        var currentHistory=service.history(f.analyst,f.org,f.store,received.positionId(),0,100).items();
        assertThat(currentHistory.subList(0,originalHistory.size())).isEqualTo(originalHistory);
        assertThat(currentHistory).extracting(Movement::operation).contains(InventoryOperation.RECONCILE,InventoryOperation.REMEDIATE);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.inventory_projection_repair WHERE org_id=:org AND store_id=:store AND position_id=:position")
                .param("org",f.org).param("store",f.store).param("position",received.positionId()).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org AND resource_id=:position AND action='INVENTORY_PROJECTION_REBUILT'")
                .param("org",f.org).param("position",received.positionId()).query(Long.class).single()).isEqualTo(1);
        assertThatThrownBy(()->jdbc.sql("UPDATE stockrescue.inventory_projection_repair SET reason='rewritten' WHERE org_id=:org AND store_id=:store AND position_id=:position")
                .param("org",f.org).param("store",f.store).param("position",received.positionId()).update())
                .isInstanceOf(org.springframework.dao.DataAccessException.class).hasMessageContaining("History rows are immutable");
        var clean=reconciliation.reconcile(f.owner,f.org,f.store);
        assertThat(clean.severity()).isEqualTo("CLEAN");
        assertThat(snapshot(received).buckets()).isEqualTo(new StockBuckets(4,0,0,1));
        assertThat(service.releaseHold(f.operator,f.org,f.store,new AllocationChange(change(received.positionId(),1),held.allocationId())).buckets())
                .isEqualTo(new StockBuckets(4,0,0,0));
    }

    @Test void reconciliationWaitsForAnOverlappingStockTransactionAndThenSeesItsCommittedMovement() throws Exception {
        var received=receive(3);
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var reconcileStarted=new CountDownLatch(1);
        try(var workers=Executors.newFixedThreadPool(2)) {
            var writer=workers.submit(()->withCorrelation(()->transactions.execute(status->{
                service.reserveStock(f.operator,f.org,f.store,change(received.positionId(),1));entered.countDown();barrier(release);return true;
            })));
            assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();
            var scanner=workers.submit(()->withCorrelation(()->{reconcileStarted.countDown();return reconciliation.reconcile(f.owner,f.org,f.store);}));
            assertThat(reconcileStarted.await(10,TimeUnit.SECONDS)).isTrue();
            await().atMost(Duration.ofSeconds(10)).untilAsserted(()->assertThat(jdbc.sql("""
                    SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock'
                    """).query(Long.class).single()).isPositive());
            assertThat(scanner.isDone()).isFalse();
            release.countDown();writer.get(20,TimeUnit.SECONDS);
            assertThat(scanner.get(20,TimeUnit.SECONDS).severity()).isEqualTo("CLEAN");
            assertThat(snapshot(received).buckets()).isEqualTo(new StockBuckets(3,1,0,0));
        } finally { release.countDown(); }
    }

    @Test void allStockAuditAndOutboxEffectsRollBackWhenTheCallerFailsBeforeCommit() {
        var received=receive(2); long before=stockAudits();
        assertThatThrownBy(()->transactions.executeWithoutResult(status->{
            service.reserveStock(f.operator,f.org,f.store,change(received.positionId(),1));
            assertThat(count("inventory_outbox_event")).isEqualTo(2);assertThat(count("inventory_outbox_delivery")).isEqualTo(2);
            assertThat(stockAudits()).isEqualTo(before+1);
            throw new IllegalStateException("injected failure after audit and outbox");
        })).isInstanceOf(IllegalStateException.class).hasMessage("injected failure after audit and outbox");
        assertThat(snapshot(received).buckets()).isEqualTo(new StockBuckets(2,0,0,0));
        assertThat(count("stock_allocation")).isZero();assertThat(count("inventory_command_receipt")).isEqualTo(1);
        assertThat(count("stock_movement")).isEqualTo(1);assertThat(count("inventory_outbox_event")).isEqualTo(1);
        assertThat(count("inventory_outbox_delivery")).isEqualTo(1);assertThat(stockAudits()).isEqualTo(before);
    }

    @Test void aZeroRowProjectionCasRollsBackTheNewLedgerLineAndCommand() {
        var received=receive(2);
        assertThatThrownBy(()->transactions.executeWithoutResult(status->{
            jdbc.sql("CREATE FUNCTION stockrescue.test_skip_inventory_projection() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.id='"+received.positionId()+"'::uuid THEN RETURN NULL; END IF; RETURN NEW; END; $$").update();
            jdbc.sql("CREATE TRIGGER test_skip_inventory_projection BEFORE UPDATE ON stockrescue.stock_position FOR EACH ROW EXECUTE FUNCTION stockrescue.test_skip_inventory_projection()").update();
            service.recordSale(f.owner,f.org,f.store,change(received.positionId(),1));
        })).isInstanceOf(InventoryFailure.class).satisfies(error->assertThat(((InventoryFailure)error).kind()).isEqualTo(Kind.CONFLICT));
        assertThat(snapshot(received).buckets().onHand()).isEqualTo(2);
        assertThat(count("stock_movement")).isEqualTo(1);assertThat(count("inventory_outbox_event")).isEqualTo(1);
    }

    @Test void kafkaAckCrashReplaysTheSameEventWithoutDuplicatingItsInboxOrProjection() {
        var received=receive(3);
        var event=outboxFor(received.positionId(),1);
        var before=snapshot(received);
        double duplicatesBefore=messagingMetrics.duplicateCount();
        String suffix=UUID.randomUUID().toString().replace("-","");
        String sequence="test_publish_failure_"+suffix,function="test_publish_failure_"+suffix,trigger="test_publish_failure_"+suffix;
        jdbc.sql("CREATE SEQUENCE stockrescue."+sequence).update();
        jdbc.sql("CREATE FUNCTION stockrescue."+function+"() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                +"IF NEW.event_id='"+event.id()+"'::uuid AND NEW.published_at IS NOT NULL "
                +"AND nextval('stockrescue."+sequence+"')=1 THEN RAISE EXCEPTION 'injected failure after broker acknowledgement'; END IF; "
                +"RETURN NEW; END; $$").update();
        jdbc.sql("CREATE TRIGGER "+trigger+" BEFORE UPDATE ON stockrescue.inventory_outbox_delivery FOR EACH ROW EXECUTE FUNCTION stockrescue."+function+"()").update();
        try {
            await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
                relay.dispatchOnce();
                assertThat(inboxCount(event.id())).isEqualTo(1);
            });
            assertThat(publishedAt(event.id())).isNull();
            assertThat(snapshot(received)).isEqualTo(before);
            assertThat(jdbc.sql("UPDATE stockrescue.inventory_outbox_delivery SET lease_until=clock_timestamp()-interval '1 second' WHERE event_id=:event")
                    .param("event",event.id()).update()).isEqualTo(1);
            await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
                relay.dispatchOnce();
                assertThat(publishedAt(event.id())).isNotNull();
            });
        } finally {
            jdbc.sql("DROP TRIGGER "+trigger+" ON stockrescue.inventory_outbox_delivery").update();
            jdbc.sql("DROP FUNCTION stockrescue."+function+"()").update();
            jdbc.sql("DROP SEQUENCE stockrescue."+sequence).update();
        }
        await().atMost(Duration.ofSeconds(10)).untilAsserted(()->assertThat(messagingMetrics.duplicateCount()).isGreaterThan(duplicatesBefore));
        assertThat(inboxCount(event.id())).isEqualTo(1);
        assertThat(feedCount(event.id())).isEqualTo(1);
        assertThat(projectionVersion(received.positionId())).isEqualTo(1);
        assertThat(snapshot(received)).isEqualTo(before);
    }

    @Test void consumerCommitsItsProjectionBeforeAcknowledgingAndReplayIsIdempotent() {
        var received=receive(2);
        var source=outboxFor(received.positionId(),1);
        var event=eventCodec.fromOutbox(source);
        var key=event.tenantId()+":"+event.aggregateType()+":"+event.aggregateId();
        double duplicatesBefore=messagingMetrics.duplicateCount();
        AtomicBoolean crashOnce=new AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicInteger acknowledgementAttempts=new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger successfulAcknowledgements=new java.util.concurrent.atomic.AtomicInteger();
        var durableBeforeAcknowledgements=new ArrayList<Boolean>();
        var record=new ConsumerRecord<>("stockrescue.inventory.events.v1",0,8_000_000_000L,key,eventCodec.encode(event));
        var acknowledgment=org.mockito.Mockito.mock(Acknowledgment.class);
        org.mockito.Mockito.doAnswer(invocation->{
            acknowledgementAttempts.incrementAndGet();
            durableBeforeAcknowledgements.add(inboxCount(source.id())==1 && feedCount(source.id())==1
                    && projectionVersion(received.positionId())==1);
            if(crashOnce.compareAndSet(true,false)) throw new IllegalStateException("simulated failure before offset acknowledgement");
            successfulAcknowledgements.incrementAndGet();
            return null;
        }).when(acknowledgment).acknowledge();
        assertThatThrownBy(()->changeListener.consume(record,acknowledgment))
                .isInstanceOfSatisfying(InventoryConsumerFailure.class,failure->{
                    assertThat(failure.category()).isEqualTo(InventoryConsumerFailure.Category.NONRETRYABLE_APP_UNKNOWN);
                    assertThat(failure).hasCauseInstanceOf(IllegalStateException.class);
                });
        assertThat(acknowledgementAttempts).hasValue(1);
        assertThat(successfulAcknowledgements).hasValue(0);
        org.mockito.Mockito.verify(acknowledgment,org.mockito.Mockito.times(1)).acknowledge();
        assertThat(inboxCount(source.id())).isEqualTo(1);
        assertThat(feedCount(source.id())).isEqualTo(1);
        assertThat(projectionVersion(received.positionId())).isEqualTo(1);
        assertThat(durableBeforeAcknowledgements).containsExactly(true);
        changeListener.consume(record,acknowledgment);
        assertThat(acknowledgementAttempts).hasValue(2);
        assertThat(successfulAcknowledgements).hasValue(1);
        assertThat(durableBeforeAcknowledgements).containsExactly(true,true);
        org.mockito.Mockito.verify(acknowledgment,org.mockito.Mockito.times(2)).acknowledge();
        assertThat(messagingMetrics.duplicateCount()).isGreaterThan(duplicatesBefore);
        assertThat(inboxCount(source.id())).isEqualTo(1);
        assertThat(feedCount(source.id())).isEqualTo(1);
        assertThat(projectionVersion(received.positionId())).isEqualTo(1);
    }

    @Test void lowerAggregateVersionCannotReplaceAnAlreadyAppliedNewerSnapshot() {
        var received=receive(3);
        var versionOne=outboxFor(received.positionId(),1);
        var sale=service.recordSale(f.owner,f.org,f.store,change(received.positionId(),1));
        var versionTwo=outboxFor(received.positionId(),2);
        var newer=eventCodec.fromOutbox(versionTwo);
        var older=eventCodec.fromOutbox(versionOne);
        var key=newer.tenantId()+":"+newer.aggregateType()+":"+newer.aggregateId();
        assertThat(changeProcessor.process(key,eventCodec.encode(newer))).isEqualTo(InventoryChangeProcessor.Outcome.APPLIED);
        assertThat(changeProcessor.process(key,eventCodec.encode(older))).isEqualTo(InventoryChangeProcessor.Outcome.STALE);
        assertThat(projectionVersion(received.positionId())).isEqualTo(2);
        assertThat(jdbc.sql("SELECT processing_outcome FROM stockrescue.inventory_inbox WHERE event_id=:event")
                .param("event",versionOne.id()).query(String.class).single()).isEqualTo("STALE");
        assertThat(snapshot(received).buckets()).isEqualTo(sale.buckets());
        assertThat(snapshot(received).version()).isEqualTo(sale.positionVersion());
    }

    @Test void spoofedTenantMalformedAndUnsupportedRecordsAreParkedBeforeTheirOffsetsAreAcknowledged() {
        var received=receive(2);
        var source=outboxFor(received.positionId(),1);
        var trusted=eventCodec.fromOutbox(source);
        var spoofed=new InventoryStockChangedEvent(trusted.eventId(),trusted.eventType(),trusted.schemaVersion(),trusted.occurredAt(),
                f.otherOrg,trusted.aggregateType(),trusted.aggregateId(),trusted.aggregateVersion(),trusted.correlationId(),
                trusted.causationId(),trusted.dataClassification(),trusted.data());
        var key=spoofed.tenantId()+":"+spoofed.aggregateType()+":"+spoofed.aggregateId();
        var unsupported=eventCodec.encode(trusted).replaceFirst("\"schemaVersion\"\\s*:\\s*1","\"schemaVersion\":2");
        var invalidCorrelation=eventCodec.encode(trusted).replaceFirst("\"correlationId\"\\s*:\\s*\"[^\"]*\"","\"correlationId\":7");
        var trustedPayload=eventCodec.encode(trusted);
        var unknownType=trustedPayload.replace("\"eventType\":\"InventoryStockChanged\"", "\"eventType\":\"UnknownStockEvent\"");
        var duplicateType=trustedPayload.replace("\"eventType\":\"InventoryStockChanged\"",
                "\"eventType\":\"InventoryStockChanged\",\"eventType\":\"InventoryStockChanged\"");
        var records=List.of(
                new ConsumerRecord<>("stockrescue.inventory.events.v1",0,8_000_000_001L,key,eventCodec.encode(spoofed)),
                new ConsumerRecord<>("stockrescue.inventory.events.v1",0,8_000_000_002L,"invalid",unsupported),
                new ConsumerRecord<>("stockrescue.inventory.events.v1",0,8_000_000_003L,"invalid","not-json"),
                new ConsumerRecord<>("stockrescue.inventory.events.v1",0,8_000_000_004L,key,invalidCorrelation),
                new ConsumerRecord<>("stockrescue.inventory.events.v1",0,8_000_000_005L,key,unknownType),
                new ConsumerRecord<>("stockrescue.inventory.events.v1",0,8_000_000_006L,key,duplicateType));
        MessageListenerContainer container=listeners.getListenerContainer("inventory-change-projection");
        haltInventoryConsumer();
        try {
            for(var record:records) {
                var acknowledgment=org.mockito.Mockito.mock(Acknowledgment.class);
                changeListener.consume(record,acknowledgment);
                org.mockito.Mockito.verify(acknowledgment).acknowledge();
            }
        } finally {
            resumeInventoryConsumer();
            await().atMost(Duration.ofSeconds(10)).until(container::isRunning);
        }
        assertThat(jdbc.sql("SELECT failure_code FROM stockrescue.inventory_consumer_parked_event WHERE record_offset>=8000000001 ORDER BY record_offset")
                .query(String.class).list()).containsExactly("OUTBOX_EVENT_MISMATCH","UNSUPPORTED_SCHEMA_VERSION","MALFORMED_EVENT",
                        "MALFORMED_EVENT","UNSUPPORTED_EVENT_TYPE","MALFORMED_EVENT");
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.inventory_consumer_parked_event WHERE record_offset>=8000000001 AND octet_length(payload_digest)=32")
                .query(Long.class).single()).isEqualTo(6);
        assertThat(inboxCount(source.id())).isZero();
        assertThat(feedCount(source.id())).isZero();
        assertThat(snapshot(received).buckets().onHand()).isEqualTo(2);
    }

    @Test void brokerFailureLeavesCommittedStockAndOutboxAvailableForLaterDelivery() {
        var received=receive(2);
        var source=outboxFor(received.positionId(),1);
        assertThat(count("stock_movement")).isEqualTo(1);
        AtomicBoolean failOnce=new AtomicBoolean(true);
        doAnswer(invocation->{
            @SuppressWarnings("unchecked") var record=(ProducerRecord<String,String>)invocation.getArgument(0);
            if(record.value().contains(source.id().toString())&&failOnce.compareAndSet(true,false))
                return java.util.concurrent.CompletableFuture.failedFuture(new org.springframework.kafka.KafkaException("simulated broker outage"));
            return invocation.callRealMethod();
        }).when(kafka).send(org.mockito.ArgumentMatchers.any(ProducerRecord.class));
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
            relay.dispatchOnce();
            assertThat(outboxAttempts(source.id())).isPositive();
        });
        assertThat(publishedAt(source.id())).isNull();
        assertThat(snapshot(received).buckets().onHand()).isEqualTo(2);
        assertThat(lastDeliveryError(source.id())).isEqualTo("BROKER_UNAVAILABLE");
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
            relay.dispatchOnce();
            assertThat(publishedAt(source.id())).isNotNull();
        });
    }

    @Test void committedInventoryRemainsPendingDuringKafkaOutageAndDrainsAfterRecovery() {
        boolean paused=false;
        Result received;
        InventoryOutboxRepository.OutboxEvent event;
        try {
            KAFKA.getDockerClient().pauseContainerCmd(KAFKA.getContainerId()).exec();
            paused=true;
            received=receive(2);
            event=outboxFor(received.positionId(),1);
            assertThat(publishedAt(event.id())).isNull();
            relay.dispatchOnce();
            assertThat(publishedAt(event.id())).isNull();
            assertThat(outboxAttempts(event.id())).isPositive();
            assertThat(snapshot(received).buckets().onHand()).isEqualTo(2);
        } finally {
            if(paused) KAFKA.getDockerClient().unpauseContainerCmd(KAFKA.getContainerId()).exec();
        }
        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(200)).untilAsserted(()->{
            relay.dispatchOnce();
            assertThat(publishedAt(event.id())).isNotNull();
            assertThat(inboxCount(event.id())).isEqualTo(1);
            assertThat(projectionVersion(received.positionId())).isEqualTo(1);
        });
        assertThat(feedCount(event.id())).isEqualTo(1);
        assertThat(snapshot(received).buckets().onHand()).isEqualTo(2);
    }

    @Test void opaqueCorrelationSurvivesOutboxKafkaAndConsumerWithoutDuplicateStock() {
        String correlationId="inventory-review-123";
        Result received;
        try(var ignored=MDC.putCloseable("correlationId",correlationId)) {
            received=receive(2);
        }
        var source=outboxFor(received.positionId(),1);
        var committed=snapshot(received);
        assertThat(source.correlationId()).isEqualTo(correlationId);
        assertThat(source.payload()).contains(correlationId);
        var publishedRecord=new AtomicReference<ProducerRecord<?,?>>();
        doAnswer(invocation->{
            ProducerRecord<?,?> record=invocation.getArgument(0);
            if(source.id().equals(eventCodec.eventIdOrNull(String.valueOf(record.value())))) publishedRecord.set(record);
            return invocation.callRealMethod();
        }).when(kafka).send(org.mockito.ArgumentMatchers.any(ProducerRecord.class));

        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
            relay.dispatchOnce();
            assertThat(publishedAt(source.id())).isNotNull();
            assertThat(inboxCount(source.id())).isEqualTo(1);
            assertThat(projectionVersion(received.positionId())).isEqualTo(1);
        });

        assertThat(publishedRecord).hasValueSatisfying(record->
                assertThat(eventCodec.eventIdOrNull(String.valueOf(record.value()))).isEqualTo(source.id()));
        var published=publishedRecord.get();
        String key=String.valueOf(published.key()),payload=String.valueOf(published.value());
        var decoded=eventCodec.decode(payload);
        assertThat(decoded.correlationId()).isEqualTo(correlationId);
        assertThat(changeProcessor.process(key,payload)).isEqualTo(InventoryChangeProcessor.Outcome.DUPLICATE);
        assertThat(inboxCount(source.id())).isEqualTo(1);
        assertThat(feedCount(source.id())).isEqualTo(1);
        assertThat(snapshot(received)).isEqualTo(committed);
    }

    @Test void invalidInternalCorrelationRollsBackTheStockAndOutboxTransaction() {
        try(var ignored=MDC.putCloseable("correlationId","invalid correlation")) {
            assertThatThrownBy(()->receive(2)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(count("stock_movement")).isZero();
        assertThat(count("inventory_outbox_event")).isZero();
    }

    @Test void outboxCorrelationMustBeSafeAndMatchItsImmutablePayload() {
        var received=receive(2);
        var source=outboxFor(received.positionId(),1);
        var mismatchedPayload=new InventoryOutboxRepository.OutboxEvent(source.id(),source.organizationId(),source.storeId(),
                source.movementId(),source.positionId(),source.aggregateVersion(),source.eventType(),source.schemaVersion(),
                source.payload().replace(source.correlationId(),"inventory-review-123"),source.correlationId(),source.occurredAt(),
                source.leaseOwner(),source.claimVersion(),source.attemptCount(),source.leaseUntil());
        assertThatThrownBy(()->eventCodec.fromOutbox(mismatchedPayload))
                .isInstanceOfSatisfying(com.stockrescue.inventory.messaging.InventoryEventContractException.class,
                        error->assertThat(error.code()).isEqualTo("OUTBOX_CONTRACT_INVALID"));

        var unsafeCorrelation=new InventoryOutboxRepository.OutboxEvent(source.id(),source.organizationId(),source.storeId(),
                source.movementId(),source.positionId(),source.aggregateVersion(),source.eventType(),source.schemaVersion(),
                source.payload(),"invalid correlation",source.occurredAt(),source.leaseOwner(),source.claimVersion(),
                source.attemptCount(),source.leaseUntil());
        assertThatThrownBy(()->eventCodec.fromOutbox(unsafeCorrelation))
                .isInstanceOfSatisfying(com.stockrescue.inventory.messaging.InventoryEventContractException.class,
                        error->assertThat(error.code()).isEqualTo("OUTBOX_CONTRACT_INVALID"));
    }

    @Test void inventoryConsumerContinuesProcessingAfterItsGroupRebalances() {
        var container=listeners.getListenerContainer("inventory-change-projection");
        assertThat(container).isNotNull();
        haltInventoryConsumer();
        assertThat(container.isRunning()).isFalse();
        resumeInventoryConsumer();
        await().atMost(Duration.ofSeconds(15)).until(container::isRunning);

        var received=receive(2);
        var event=outboxFor(received.positionId(),1);
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
            relay.dispatchOnce();
            assertThat(publishedAt(event.id())).isNotNull();
            assertThat(inboxCount(event.id())).isEqualTo(1);
            assertThat(projectionVersion(received.positionId())).isEqualTo(1);
        });
        assertThat(feedCount(event.id())).isEqualTo(1);
        assertThat(snapshot(received).buckets().onHand()).isEqualTo(2);
    }

    @Test void databaseRecoveryRetriesTheSameOffsetAndAppliesLaterVersionsInOrder() throws Exception {
        var received=receive(3);
        service.recordSale(f.owner,f.org,f.store,change(received.positionId(),1));
        var first=outboxFor(received.positionId(),1);
        var second=outboxFor(received.positionId(),2);
        var committed=snapshot(received);
        var container=listeners.getListenerContainer("inventory-change-projection");
        assertThat(container).isInstanceOf(ConcurrentMessageListenerContainer.class);
        var concurrentContainer=(ConcurrentMessageListenerContainer<?,?>)container;
        assertThat(concurrentContainer.getContainers()).hasSize(3);
        var metadata=captureOutboxMetadata();
        var databaseUnavailable=new AtomicBoolean();
        haltInventoryConsumer();
        doAnswer(invocation->{
            if(databaseUnavailable.get()) throw new java.sql.SQLException("injected PostgreSQL connection outage");
            return invocation.callRealMethod();
        }).when(dataSource).getConnection();
        try {
            await().atMost(Duration.ofSeconds(15)).untilAsserted(()->{
                relay.dispatchOnce();
                assertThat(metadata).containsKeys(first.id(),second.id());
                assertThat(publishedAt(first.id())).isNotNull();
                assertThat(publishedAt(second.id())).isNotNull();
            });
            var firstMetadata=metadata.get(first.id());
            var secondMetadata=metadata.get(second.id());
            assertThat(firstMetadata.partition()).isEqualTo(secondMetadata.partition());
            assertThat(firstMetadata.offset()).isLessThan(secondMetadata.offset());

            double retriesBefore=messagingMetrics.consumerRetryCount();
            var partition=new TopicPartition(firstMetadata.topic(),firstMetadata.partition());
            databaseUnavailable.set(true);
            resumeInventoryConsumer();
            awaitRetryingRecord(firstMetadata.topic(),firstMetadata.partition(),firstMetadata.offset(),retriesBefore,6d);
            assertThat(container.isRunning()).isTrue();
            assertThat(concurrentContainer.isChildRunning()).isTrue();
            assertThat(inventoryMessagingHealth.health().getStatus().getCode()).isEqualTo("DOWN");
            assertThat(container.isRunning()).isTrue();
            assertThat(directCommittedOffset(partition)).isLessThanOrEqualTo(firstMetadata.offset());
            assertThat(directEventCount("inventory_inbox",first.id())).isZero();
            assertThat(directEventCount("inventory_change_feed",first.id())).isZero();
            assertThat(directProjectionVersion(received.positionId())).isZero();

            haltInventoryConsumer();
            await().atMost(Duration.ofSeconds(10)).until(()->!container.isRunning());
            assertThat(messagingMetrics.retryingRecordCount()).isZero();
            assertThat(messagingMetrics.failedRecords()).isEmpty();
            assertThat(directCommittedOffset(partition)).isLessThanOrEqualTo(firstMetadata.offset());
            resumeInventoryConsumer();
            await().atMost(Duration.ofSeconds(15)).untilAsserted(()->{
                assertThat(messagingMetrics.retryingRecordCount()).isPositive();
                assertThat(inventoryMessagingHealth.health().getStatus().getCode()).isEqualTo("DOWN");
            });
            double listenerRestartsAfterRecoveryResume=messagingMetrics.consumerListenerRestartAttemptCount();
            assertThat(directCommittedOffset(partition)).isLessThanOrEqualTo(firstMetadata.offset());

            databaseUnavailable.set(false);
            await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
                assertThat(inboxCount(first.id())).isEqualTo(1);
                assertThat(inboxCount(second.id())).isEqualTo(1);
                assertThat(feedCount(first.id())).isEqualTo(1);
                assertThat(feedCount(second.id())).isEqualTo(1);
                assertThat(projectionVersion(received.positionId())).isEqualTo(2);
                assertThat(directCommittedOffset(partition)).isGreaterThan(secondMetadata.offset());
            });
            assertThat(jdbc.sql("SELECT aggregate_version FROM stockrescue.inventory_change_feed "
                    +"WHERE consumer_name='inventory-change-projection-v1' AND position_id=:position ORDER BY aggregate_version")
                    .param("position",received.positionId()).query(Integer.class).list()).containsExactly(1,2);
            assertThat(snapshot(received)).isEqualTo(committed);
            for(UUID eventId:List.of(first.id(),second.id())) {
                assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.inventory_inbox WHERE event_id=:event AND org_id<>:org")
                        .param("event",eventId).param("org",f.org).query(Long.class).single()).isZero();
                assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.inventory_change_projection WHERE event_id=:event AND org_id<>:org")
                        .param("event",eventId).param("org",f.org).query(Long.class).single()).isZero();
            }
            assertThat(messagingMetrics.retryingRecordCount()).isZero();
            assertThat(messagingStartup.state()).isEqualTo(InventoryMessagingStartup.State.RUNNING);
            assertThat(messagingMetrics.consumerListenerRestartAttemptCount()).isEqualTo(listenerRestartsAfterRecoveryResume);
            await().atMost(Duration.ofSeconds(10)).untilAsserted(()->{
                assertThat(messagingStartup.state()).isEqualTo(InventoryMessagingStartup.State.RUNNING);
                assertThat(inventoryMessagingHealth.health().getStatus().getCode()).isEqualTo("UP");
            });
        } finally {
            databaseUnavailable.set(false);
            doCallRealMethod().when(dataSource).getConnection();
            if(!container.isRunning()) {
                resumeInventoryConsumer();
                await().atMost(Duration.ofSeconds(15)).until(container::isRunning);
            }
        }
    }

    @Test void failedPoisonParkingInsertKeepsItsOffsetUncommittedUntilDurableAndThenContinues() throws Exception {
        var received=receive(2);
        var source=outboxFor(received.positionId(),1);
        var event=eventCodec.fromOutbox(source);
        String key=event.tenantId()+":"+event.aggregateType()+":"+event.aggregateId();
        var container=listeners.getListenerContainer("inventory-change-projection");
        var metadata=captureOutboxMetadata();
        var parkingUnavailable=new AtomicBoolean();
        haltInventoryConsumer();
        await().atMost(Duration.ofSeconds(10)).until(()->!container.isRunning());
        doAnswer(invocation->{
            var connection=(java.sql.Connection)invocation.callRealMethod();
            return java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{java.sql.Connection.class},(proxy,method,args)->{
                if(method.getName().equals("prepareStatement") && parkingUnavailable.get() && args!=null && args.length>0
                        && String.valueOf(args[0]).toLowerCase(java.util.Locale.ROOT)
                                .contains("insert into stockrescue.inventory_consumer_parked_event")) {
                    throw new java.sql.SQLException("injected parked-event persistence failure");
                }
                try { return method.invoke(connection,args); }
                catch(java.lang.reflect.InvocationTargetException failure) { throw failure.getCause(); }
            });
        }).when(dataSource).getConnection();
        try {
            var poison=(SendResult<?,?>)kafka.send(new ProducerRecord<>(inventoryTopic,key,"not-json"))
                    .get(10,TimeUnit.SECONDS);
            var poisonMetadata=poison.getRecordMetadata();
            var poisonPartition=new TopicPartition(poisonMetadata.topic(),poisonMetadata.partition());
            relay.dispatchOnce();
            await().atMost(Duration.ofSeconds(15)).untilAsserted(()->{
                assertThat(metadata).containsKey(source.id());
                assertThat(publishedAt(source.id())).isNotNull();
            });
            var validMetadata=metadata.get(source.id());
            assertThat(validMetadata.partition()).isEqualTo(poisonMetadata.partition());
            assertThat(validMetadata.offset()).isGreaterThan(poisonMetadata.offset());

            parkingUnavailable.set(true);
            double retriesBefore=messagingMetrics.consumerRetryCount();
            resumeInventoryConsumer();
            awaitRetryingRecord(poisonMetadata.topic(),poisonMetadata.partition(),poisonMetadata.offset(),retriesBefore,5d);
            assertThat(container.isRunning()).isTrue();
            assertThat(inventoryMessagingHealth.health().getStatus().getCode()).isEqualTo("DOWN");
            assertThat(directParkedEventCount(poisonPartition.topic(),poisonPartition.partition(),poisonMetadata.offset())).isZero();
            assertThat(directCommittedOffset(poisonPartition)).isLessThanOrEqualTo(poisonMetadata.offset());
            assertThat(directEventCount("inventory_inbox",source.id())).isZero();
            assertThat(directEventCount("inventory_change_feed",source.id())).isZero();

            parkingUnavailable.set(false);
            await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
                assertThat(directParkedEventCount(poisonPartition.topic(),poisonPartition.partition(),poisonMetadata.offset())).isEqualTo(1);
                assertThat(inboxCount(source.id())).isEqualTo(1);
                assertThat(feedCount(source.id())).isEqualTo(1);
                assertThat(directCommittedOffset(poisonPartition)).isGreaterThan(validMetadata.offset());
            });
            assertThat(validMetadata).isNotNull();
            assertThat(jdbc.sql("SELECT failure_code FROM stockrescue.inventory_consumer_parked_event "
                    +"WHERE topic=:topic AND partition_id=:partition AND record_offset=:offset")
                    .param("topic",poisonPartition.topic()).param("partition",poisonPartition.partition())
                    .param("offset",poisonMetadata.offset()).query(String.class).single()).isEqualTo("MALFORMED_EVENT");
            await().atMost(Duration.ofSeconds(15)).untilAsserted(()->{
                assertThat(messagingMetrics.retryingRecordCount()).isZero();
                assertThat(inventoryMessagingHealth.health().getStatus().getCode()).isEqualTo("UP");
            });
        } finally {
            parkingUnavailable.set(false);
            doCallRealMethod().when(dataSource).getConnection();
            if(!container.isRunning()) {
                resumeInventoryConsumer();
                await().atMost(Duration.ofSeconds(15)).until(container::isRunning);
            }
        }
    }

    @Test void deterministicProjectionFaultPausesItsPartitionAndResumesTheSameOffsetAfterCorrection() throws Exception {
        var received=receive(2);
        var source=outboxFor(received.positionId(),1);
        var container=listeners.getListenerContainer("inventory-change-projection");
        var metadata=captureOutboxMetadata();
        haltInventoryConsumer();
        await().atMost(Duration.ofSeconds(10)).until(()->!container.isRunning());
        var function="test_block_inventory_projection";
        var trigger="test_block_inventory_projection";
        try {
            jdbc.sql("CREATE FUNCTION stockrescue."+function+"() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                    +"IF NEW.event_id='"+source.id()+"'::uuid THEN RAISE EXCEPTION 'injected projection invariant failure' USING ERRCODE='23514'; END IF; "
                    +"RETURN NEW; END; $$").update();
            jdbc.sql("CREATE TRIGGER "+trigger+" BEFORE INSERT ON stockrescue.inventory_inbox FOR EACH ROW EXECUTE FUNCTION stockrescue."+function+"()").update();
            relay.dispatchOnce();
            await().atMost(Duration.ofSeconds(15)).untilAsserted(()->{
                assertThat(metadata).containsKey(source.id());
                assertThat(publishedAt(source.id())).isNotNull();
            });
            var eventMetadata=metadata.get(source.id());
            var partition=new TopicPartition(eventMetadata.topic(),eventMetadata.partition());
            resumeInventoryConsumer();
            await().atMost(Duration.ofSeconds(15)).untilAsserted(()->{
                assertThat(messagingMetrics.blockedPartitionCount()).isEqualTo(1);
                assertThat(messagingMetrics.pausedPartitionCount()).isPositive();
                assertThat(messagingMetrics.failedRecords()).singleElement().satisfies(failed->{
                    assertThat(failed.topic()).isEqualTo(eventMetadata.topic());
                    assertThat(failed.partition()).isEqualTo(eventMetadata.partition());
                    assertThat(failed.offset()).isEqualTo(eventMetadata.offset());
                    assertThat(failed.category()).isEqualTo("NONRETRYABLE_APP_UNKNOWN");
                });
                assertThat(inventoryMessagingHealth.health().getDetails().get("state")).isEqualTo("blocked");
                assertThat(inventoryMessagingHealth.health().getStatus().getCode()).isEqualTo("DOWN");
            });
            assertThat(directCommittedOffset(partition)).isLessThanOrEqualTo(eventMetadata.offset());
            assertThat(directEventCount("inventory_inbox",source.id())).isZero();

            haltInventoryConsumer();
            await().atMost(Duration.ofSeconds(10)).until(()->!container.isRunning());
            assertThat(messagingMetrics.retryingRecordCount()).isZero();
            assertThat(messagingMetrics.blockedPartitionCount()).isZero();
            assertThat(messagingMetrics.pausedPartitionCount()).isZero();
            assertThat(messagingMetrics.failedRecords()).isEmpty();
            assertThat(directCommittedOffset(partition)).isLessThanOrEqualTo(eventMetadata.offset());
            jdbc.sql("DROP TRIGGER "+trigger+" ON stockrescue.inventory_inbox").update();
            jdbc.sql("DROP FUNCTION stockrescue."+function+"()").update();
            resumeInventoryConsumer();
            await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
                assertThat(inboxCount(source.id())).isEqualTo(1);
                assertThat(feedCount(source.id())).isEqualTo(1);
                assertThat(directCommittedOffset(partition)).isGreaterThan(eventMetadata.offset());
                assertThat(messagingMetrics.retryingRecordCount()).isZero();
                assertThat(messagingMetrics.blockedPartitionCount()).isZero();
                assertThat(messagingMetrics.pausedPartitionCount()).isZero();
                assertThat(messagingMetrics.failedRecords()).isEmpty();
                assertThat(messagingMetrics.lastSuccessfulProcessingEpochSeconds()).isPositive();
                assertThat(inventoryMessagingHealth.health().getStatus().getCode()).isEqualTo("UP");
            });
        } finally {
            jdbc.sql("DROP TRIGGER IF EXISTS "+trigger+" ON stockrescue.inventory_inbox").update();
            jdbc.sql("DROP FUNCTION IF EXISTS stockrescue."+function+"()").update();
            if(!container.isRunning()) {
                resumeInventoryConsumer();
                await().atMost(Duration.ofSeconds(15)).until(container::isRunning);
            }
        }
    }

    @Test void expiredRelayLeaseFencesTheOldOwnerFromPublishingRetryingOrParking() {
        receive(1);
        var firstOwner=UUID.randomUUID();
        var nextOwner=UUID.randomUUID();
        var stale=outbox.claimDue(firstOwner,1,Duration.ofSeconds(20)).getFirst();
        assertThat(stale.leaseOwner()).isEqualTo(firstOwner);
        assertThat(jdbc.sql("UPDATE stockrescue.inventory_outbox_delivery SET lease_until=clock_timestamp()-interval '1 second' WHERE event_id=:event")
                .param("event",stale.id()).update()).isEqualTo(1);
        var current=outbox.claimDue(nextOwner,1,Duration.ofSeconds(20)).getFirst();
        assertThat(current.id()).isEqualTo(stale.id());
        assertThat(current.claimVersion()).isEqualTo(stale.claimVersion()+1);
        assertThat(outbox.markPublished(stale)).isFalse();
        assertThat(outbox.scheduleRetry(stale,"BROKER_UNAVAILABLE",Duration.ofSeconds(1))).isFalse();
        assertThat(outbox.park(stale,"OUTBOX_CONTRACT_INVALID")).isFalse();
        assertThat(outbox.scheduleRetry(current,"BROKER_UNAVAILABLE",Duration.ofMillis(1))).isTrue();
    }

    @Test void relayClaimingCannotReorderVersionsOfTheSamePosition() throws Exception {
        var received=receive(3);
        var versionOne=outboxFor(received.positionId(),1);
        service.recordSale(f.owner,f.org,f.store,change(received.positionId(),1));
        var versionTwo=outboxFor(received.positionId(),2);
        var owner=UUID.randomUUID();
        var laterClaim=new AtomicReference<InventoryOutboxRepository.OutboxEvent>();
        var reordered=new AtomicBoolean();
        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(100)).until(()->{
            var claims=outbox.claimDue(owner,5,Duration.ofSeconds(30));
            boolean first=claims.stream().anyMatch(claim->claim.id().equals(versionOne.id()));
            boolean second=claims.stream().anyMatch(claim->claim.id().equals(versionTwo.id()));
            if(first) {
                if(second) reordered.set(true);
                var firstVersion=claims.stream().filter(claim->claim.id().equals(versionOne.id())).findFirst().orElseThrow();
                publishClaim(firstVersion);
                assertThat(outbox.markPublished(firstVersion)).isTrue();
                claims.stream().filter(claim->!claim.id().equals(versionOne.id()))
                        .forEach(claim->outbox.scheduleRetry(claim,"BROKER_UNAVAILABLE",Duration.ofMillis(1)));
            } else {
                claims.forEach(claim->outbox.scheduleRetry(claim,"BROKER_UNAVAILABLE",Duration.ofMillis(1)));
            }
            return first;
        });
        assertThat(reordered).isFalse();
        await().atMost(Duration.ofSeconds(15)).untilAsserted(()->assertThat(inboxCount(versionOne.id())).isEqualTo(1));
        var nextOwner=UUID.randomUUID();
        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(100)).until(()->{
            var claims=outbox.claimDue(nextOwner,5,Duration.ofSeconds(30));
            var later=claims.stream().filter(claim->claim.id().equals(versionTwo.id())).findFirst().orElse(null);
            if(later!=null) laterClaim.set(later);
            claims.forEach(claim->outbox.scheduleRetry(claim,"BROKER_UNAVAILABLE",Duration.ofMillis(1)));
            return later!=null;
        });
        assertThat(laterClaim.get().aggregateVersion()).isEqualTo(versionOne.aggregateVersion()+1);
    }

    @Test void parkedAggregateResumesOnlyAfterAuditedRedriveAcknowledgement() {
        var received=receive(4);
        var versionOne=outboxFor(received.positionId(),1);
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
            relay.dispatchOnce();assertThat(publishedAt(versionOne.id())).isNotNull();assertThat(inboxCount(versionOne.id())).isEqualTo(1);
        });
        service.recordSale(f.operator,f.org,f.store,change(received.positionId(),1));
        var versionTwo=outboxFor(received.positionId(),2);
        park(versionTwo);
        service.recordSale(f.operator,f.org,f.store,change(received.positionId(),1));
        var versionThree=outboxFor(received.positionId(),3);
        assertThat(outbox.claimDue(UUID.randomUUID(),5,Duration.ofSeconds(20))).noneMatch(row->row.id().equals(versionThree.id()));

        var diagnostic=parkedDiagnostic(versionTwo.id());
        assertThatThrownBy(()->redriveService.parked(f.operator,f.org,f.store,0,25)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->redriveService.redrive(f.owner,f.org,f.otherStore,versionTwo.id(),request(diagnostic,UUID.randomUUID())))
                .isInstanceOf(OrganizationUnavailableException.class);
        assertThatThrownBy(()->redriveService.parked(f.foreign,f.otherOrg,f.store,0,25))
                .isInstanceOf(OrganizationUnavailableException.class);
        assertThatThrownBy(()->redriveService.redrive(f.owner,f.org,f.store,versionTwo.id(),new RedriveRequest(
                UUID.randomUUID(),diagnostic.originalClaimVersion(),diagnostic.originalAttemptCount(),"0".repeat(64),
                "Reviewed replay","incident:inventory-42")))
                .isInstanceOfSatisfying(InventoryFailure.class,error->assertThat(error.kind()).isEqualTo(Kind.CONFLICT));
        assertThatThrownBy(()->redriveService.redrive(f.owner,f.org,f.store,versionTwo.id(),new RedriveRequest(
                UUID.randomUUID(),diagnostic.originalClaimVersion()+1,diagnostic.originalAttemptCount(),diagnostic.sourceFingerprint(),
                "Reviewed replay","incident:inventory-42")))
                .isInstanceOfSatisfying(InventoryFailure.class,error->assertThat(error.kind()).isEqualTo(Kind.CONFLICT));

        UUID revokedAdmin=f.user();UUID revokedMember=adminMembership(revokedAdmin);
        staff.revoke(f.owner,f.org,revokedMember,0,"Administrator access ended");
        assertThatThrownBy(()->redriveService.parked(revokedAdmin,f.org,f.store,0,25))
                .isInstanceOf(OrganizationUnavailableException.class);

        UUID requestId=UUID.randomUUID();var request=request(diagnostic,requestId);
        var accepted=redriveService.redrive(f.owner,f.org,f.store,versionTwo.id(),request);
        var replay=redriveService.redrive(f.owner,f.org,f.store,versionTwo.id(),request);
        assertThat(accepted.generation()).isEqualTo(1);
        assertThat(replay.generation()).isEqualTo(accepted.generation());
        assertThat(replay.state()).isEqualTo("REDRIVE_QUEUED");
        assertThatThrownBy(()->redriveService.redrive(f.owner,f.org,f.store,versionTwo.id(),new RedriveRequest(requestId,
                diagnostic.originalClaimVersion(),diagnostic.originalAttemptCount(),diagnostic.sourceFingerprint(),
                "Changed reviewed reason","incident:inventory-42")))
                .isInstanceOfSatisfying(InventoryFailure.class,error->assertThat(error.kind()).isEqualTo(Kind.IDEMPOTENCY_CONFLICT));
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org AND action='INVENTORY_OUTBOX_REDRIVE_REQUESTED' AND resource_id=:event")
                .param("org",f.org).param("event",versionTwo.id()).query(Long.class).single()).isEqualTo(1);

        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
            relay.dispatchOnce();
            assertThat(redrivePublishedAt(accepted.generation(),versionTwo.id())).isNotNull();
            assertThat(inboxCount(versionTwo.id())).isEqualTo(1);
        });
        assertThat(jdbc.sql("SELECT parked_at IS NOT NULL AND published_at IS NULL FROM stockrescue.inventory_outbox_delivery WHERE event_id=:event")
                .param("event",versionTwo.id()).query(Boolean.class).single()).isTrue();
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
            relay.dispatchOnce();assertThat(publishedAt(versionThree.id())).isNotNull();
            assertThat(projectionVersion(received.positionId())).isEqualTo(3);
        });
        assertThat(List.of(versionOne,versionTwo,versionThree).stream().map(InventoryOutboxRepository.OutboxEvent::id)
                .mapToLong(this::inboxCount).sum()).isEqualTo(3);
        assertThat(List.of(versionOne,versionTwo,versionThree).stream().map(InventoryOutboxRepository.OutboxEvent::id)
                .mapToLong(this::feedCount).sum()).isEqualTo(3);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.stock_movement WHERE org_id=:org AND store_id=:store")
                .param("org",f.org).param("store",f.store).query(Long.class).single()).isEqualTo(3);
        assertThat(redrives.unresolvedParkedCount()).isZero();
        assertThat(redriveService.redrive(f.owner,f.org,f.store,versionTwo.id(),request)).isEqualTo(accepted);
        assertThatThrownBy(()->redriveService.redrive(f.owner,f.org,f.store,versionTwo.id(),request(diagnostic,UUID.randomUUID())))
                .isInstanceOfSatisfying(InventoryFailure.class,error->assertThat(error.kind()).isEqualTo(Kind.CONFLICT));
    }

    @Test void parkedDiagnosticsDoNotBlockStoreCommandsOrChangeOutboxState() throws Exception {
        var received=receive(4);
        var versionOne=outboxFor(received.positionId(),1);
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
            relay.dispatchOnce();assertThat(publishedAt(versionOne.id())).isNotNull();
        });
        service.recordSale(f.operator,f.org,f.store,change(received.positionId(),1));
        var parkedEvent=outboxFor(received.positionId(),2);
        park(parkedEvent);

        long movementsBefore=count("stock_movement");
        long eventsBefore=count("inventory_outbox_event");
        long redrivesBefore=count("inventory_outbox_redrive_attempt");
        long auditsBefore=count("audit_entry");
        String deliveryBefore=jdbc.sql("SELECT row_to_json(d)::text FROM stockrescue.inventory_outbox_delivery d WHERE event_id=:event")
                .param("event",parkedEvent.id()).query(String.class).single();
        var readEntered=new CountDownLatch(1);
        var releaseRead=new CountDownLatch(1);
        doAnswer(invocation->{
            readEntered.countDown();
            if(!releaseRead.await(10,TimeUnit.SECONDS)) throw new AssertionError("Parked diagnostics read was not released");
            return invocation.callRealMethod();
        }).when(redrives).parked(f.org,f.store,0,101);

        try(var workers=Executors.newFixedThreadPool(2)) {
            var diagnostics=workers.submit(()->redriveService.parked(f.owner,f.org,f.store,0,100));
            assertThat(readEntered.await(10,TimeUnit.SECONDS)).isTrue();
            var mutation=workers.submit(()->withCorrelation(()->service.recordSale(f.operator,f.org,f.store,change(received.positionId(),1))));
            assertThat(mutation.get(5,TimeUnit.SECONDS).buckets().onHand()).isEqualTo(2);
            releaseRead.countDown();
            var page=diagnostics.get(10,TimeUnit.SECONDS);
            assertThat(page.items()).extracting(ParkedDiagnostic::eventId)
                    .contains(parkedEvent.id());
            assertThat(count("stock_movement")).isEqualTo(movementsBefore+1);
            assertThat(count("inventory_outbox_event")).isEqualTo(eventsBefore+1);
            assertThat(count("inventory_outbox_redrive_attempt")).isEqualTo(redrivesBefore);
            assertThat(count("audit_entry")).isEqualTo(auditsBefore+1);
            assertThat(jdbc.sql("SELECT row_to_json(d)::text FROM stockrescue.inventory_outbox_delivery d WHERE event_id=:event")
                    .param("event",parkedEvent.id()).query(String.class).single()).isEqualTo(deliveryBefore);
            redriveAndPublish(page.items().getFirst());
        } finally {
            releaseRead.countDown();
        }
        var versionThree=outboxFor(received.positionId(),3);
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
            relay.dispatchOnce();assertThat(publishedAt(versionThree.id())).isNotNull();
        });
    }

    @Test void parkedDiagnosticsKeepTheirSnapshotWhileAnAuditedRedriveRunsConcurrently() throws Exception {
        var received=receive(2);
        var parkedEvent=outboxFor(received.positionId(),1);
        park(parkedEvent);
        var before=parkedDiagnostic(parkedEvent.id());
        long attemptsBefore=count("inventory_outbox_redrive_attempt");
        long auditsBefore=jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org AND action='INVENTORY_OUTBOX_REDRIVE_REQUESTED' AND resource_id=:event")
                .param("org",f.org).param("event",parkedEvent.id()).query(Long.class).single();
        var readEntered=new CountDownLatch(1);
        var releaseRead=new CountDownLatch(1);
        doAnswer(invocation->{
            readEntered.countDown();
            if(!releaseRead.await(10,TimeUnit.SECONDS)) throw new AssertionError("Parked diagnostics read was not released");
            return invocation.callRealMethod();
        }).when(redrives).parked(f.org,f.store,0,26);

        RedriveResult accepted;
        try(var workers=Executors.newFixedThreadPool(2)) {
            var diagnostics=workers.submit(()->redriveService.parked(f.owner,f.org,f.store,0,25));
            assertThat(readEntered.await(10,TimeUnit.SECONDS)).isTrue();
            var mutation=workers.submit(()->withCorrelation(()->redriveService.redrive(f.owner,f.org,f.store,
                    parkedEvent.id(),request(before,UUID.randomUUID()))));
            accepted=mutation.get(5,TimeUnit.SECONDS);
            assertThat(accepted.state()).isEqualTo("REDRIVE_QUEUED");
            assertThat(count("inventory_outbox_redrive_attempt")).isEqualTo(attemptsBefore+1);
            assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org AND action='INVENTORY_OUTBOX_REDRIVE_REQUESTED' AND resource_id=:event")
                    .param("org",f.org).param("event",parkedEvent.id()).query(Long.class).single()).isEqualTo(auditsBefore+1);
            releaseRead.countDown();
            var snapshot=diagnostics.get(10,TimeUnit.SECONDS);
            assertThat(snapshot.items()).singleElement().satisfies(item->{
                assertThat(item.eventId()).isEqualTo(parkedEvent.id());
                assertThat(item.state()).isEqualTo("PARKED");
            });
        } finally {
            releaseRead.countDown();
        }

        assertThat(count("inventory_outbox_redrive_attempt")).isEqualTo(attemptsBefore+1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org AND action='INVENTORY_OUTBOX_REDRIVE_REQUESTED' AND resource_id=:event")
                .param("org",f.org).param("event",parkedEvent.id()).query(Long.class).single()).isEqualTo(auditsBefore+1);
        assertThat(redriveService.parked(f.owner,f.org,f.store,0,25).items()).singleElement()
                .extracting(ParkedDiagnostic::state).isEqualTo("REDRIVE_QUEUED");
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
            relay.dispatchOnce();
            assertThat(redrivePublishedAt(accepted.generation(),parkedEvent.id())).isNotNull();
        });
    }

    @Test void parkedDiagnosticsUseOneSnapshotDuringConcurrentAdministratorRevocation() throws Exception {
        var received=receive(2);
        var parkedEvent=outboxFor(received.positionId(),1);
        park(parkedEvent);
        UUID administrator=f.user();
        UUID membership=adminMembership(administrator);
        var readEntered=new CountDownLatch(1);
        var releaseRead=new CountDownLatch(1);
        doAnswer(invocation->{
            readEntered.countDown();
            if(!releaseRead.await(10,TimeUnit.SECONDS)) throw new AssertionError("Parked diagnostics read was not released");
            return invocation.callRealMethod();
        }).when(redrives).parked(f.org,f.store,0,26);

        try(var workers=Executors.newFixedThreadPool(1)) {
            var diagnostics=workers.submit(()->redriveService.parked(administrator,f.org,f.store,0,25));
            assertThat(readEntered.await(10,TimeUnit.SECONDS)).isTrue();
            staff.revoke(f.owner,f.org,membership,0,"Administrator access ended during diagnostics");
            releaseRead.countDown();
            var page=diagnostics.get(10,TimeUnit.SECONDS);
            assertThat(page.items()).extracting(ParkedDiagnostic::eventId)
                    .contains(parkedEvent.id());
            redriveAndPublish(page.items().getFirst());
        } finally {
            releaseRead.countDown();
        }
        assertThatThrownBy(()->redriveService.parked(administrator,f.org,f.store,0,25))
                .isInstanceOf(OrganizationUnavailableException.class);
    }

    @Test void parkedDiagnosticsKeepOrganizationScopeAcrossConcurrentArchive() throws Exception {
        var received=receive(2);
        var parkedEvent=outboxFor(received.positionId(),1);
        park(parkedEvent);
        var readEntered=new CountDownLatch(1);
        var releaseRead=new CountDownLatch(1);
        doAnswer(invocation->{
            readEntered.countDown();
            if(!releaseRead.await(10,TimeUnit.SECONDS)) throw new AssertionError("Parked diagnostics read was not released");
            return invocation.callRealMethod();
        }).when(redrives).parked(f.org,f.store,0,26);

        try(var workers=Executors.newFixedThreadPool(1)) {
            var diagnostics=workers.submit(()->redriveService.parked(f.owner,f.org,f.store,0,25));
            assertThat(readEntered.await(10,TimeUnit.SECONDS)).isTrue();
            jdbc.sql("UPDATE stockrescue.organization SET status='ARCHIVED',version=version+1 WHERE id=:org")
                    .param("org",f.org).update();
            releaseRead.countDown();
            var page=diagnostics.get(10,TimeUnit.SECONDS);
            assertThat(page.items()).extracting(ParkedDiagnostic::eventId)
                    .containsExactly(parkedEvent.id());
            assertThatThrownBy(()->redriveService.parked(f.owner,f.org,f.store,0,25))
                    .isInstanceOf(OrganizationUnavailableException.class);
            jdbc.sql("UPDATE stockrescue.organization SET status='ACTIVE',version=version+1 WHERE id=:org")
                    .param("org",f.org).update();
            redriveAndPublish(page.items().getFirst());
        } finally {
            releaseRead.countDown();
        }
    }

    @Test void parkedDiagnosticsRejectAnArchivedStore() {
        var received=receive(2);
        var parkedEvent=outboxFor(received.positionId(),1);
        park(parkedEvent);
        redriveAndPublish(parkedDiagnostic(parkedEvent.id()));
        storeService.archive(f.owner,f.org,f.store,0,"Store closed after stock recovery review");
        assertThatThrownBy(()->redriveService.parked(f.owner,f.org,f.store,0,25))
                .isInstanceOf(OrganizationUnavailableException.class);
    }

    @Test void redrivingAnImmutableEventNeverChangesAFrozenStockProjection() {
        var received=receive(2);
        var event=outboxFor(received.positionId(),1);
        park(event);
        corruptProjection(received.positionId(),"on_hand",3);
        var reconciliationRun=reconciliation.reconcile(f.owner,f.org,f.store);
        assertThat(reconciliationRun.severity()).isEqualTo("CRITICAL");
        var frozenBefore=snapshot(received);
        assertThat(frozenBefore.trust()).isEqualTo(com.stockrescue.inventory.domain.StockPosition.Trust.FROZEN);
        assertThat(frozenBefore.buckets().onHand()).isEqualTo(3);

        var diagnostic=parkedDiagnostic(event.id());
        var accepted=redriveService.redrive(f.owner,f.org,f.store,event.id(),request(diagnostic,UUID.randomUUID()));
        assertThat(accepted.state()).isEqualTo("REDRIVE_QUEUED");
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
            relay.dispatchOnce();
            assertThat(redrivePublishedAt(accepted.generation(),event.id())).isNotNull();
            assertThat(inboxCount(event.id())).isEqualTo(1);
        });

        var afterRedrive=snapshot(received);
        assertThat(afterRedrive.trust()).isEqualTo(com.stockrescue.inventory.domain.StockPosition.Trust.FROZEN);
        assertThat(afterRedrive.version()).isEqualTo(frozenBefore.version());
        assertThat(afterRedrive.buckets()).isEqualTo(frozenBefore.buckets());
        assertThat(count("stock_movement")).isEqualTo(2);
        assertThat(count("stock_movement_line")).isEqualTo(2);
        assertThat(count("inventory_outbox_event")).isEqualTo(2);
        assertThat(feedCount(event.id())).isEqualTo(1);
    }

    @Test void concurrentReplaysOfOneRedriveRequestReturnTheSameAcceptedResult() throws Exception {
        var received=receive(3);
        var versionOne=outboxFor(received.positionId(),1);
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
            relay.dispatchOnce();assertThat(publishedAt(versionOne.id())).isNotNull();
        });
        service.recordSale(f.operator,f.org,f.store,change(received.positionId(),1));
        var parkedEvent=outboxFor(received.positionId(),2);park(parkedEvent);
        var diagnostic=parkedDiagnostic(parkedEvent.id());
        var request=request(diagnostic,UUID.randomUUID());
        var ready=new CountDownLatch(2);var start=new CountDownLatch(1);
        try(var workers=Executors.newFixedThreadPool(2)) {
            var first=workers.submit(()->redriveRacing(f.owner,parkedEvent.id(),request,ready,start));
            var second=workers.submit(()->redriveRacing(f.owner,parkedEvent.id(),request,ready,start));
            assertThat(ready.await(10,TimeUnit.SECONDS)).isTrue();start.countDown();
            var outcomes=List.of(first.get(20,TimeUnit.SECONDS),second.get(20,TimeUnit.SECONDS));
            assertThat(outcomes).allSatisfy(outcome->assertThat(outcome.failure()).isNull());
            assertThat(outcomes.get(0).result()).isEqualTo(outcomes.get(1).result());
            assertThat(outcomes.get(0).result().generation()).isEqualTo(1);
        } finally { start.countDown(); }
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.inventory_outbox_redrive_attempt WHERE event_id=:event")
                .param("event",parkedEvent.id()).query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org AND action='INVENTORY_OUTBOX_REDRIVE_REQUESTED' AND resource_id=:event")
                .param("org",f.org).param("event",parkedEvent.id()).query(Long.class).single()).isEqualTo(1);
    }

    @Test void concurrentAdministratorsAndExpiredRedriveLeasesCannotCreateOrPublishStaleGenerations() throws Exception {
        var received=receive(3);
        var versionOne=outboxFor(received.positionId(),1);
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
            relay.dispatchOnce();assertThat(publishedAt(versionOne.id())).isNotNull();
        });
        service.recordSale(f.operator,f.org,f.store,change(received.positionId(),1));
        var versionTwo=outboxFor(received.positionId(),2);park(versionTwo);
        var diagnostic=parkedDiagnostic(versionTwo.id());
        UUID peerAdmin=f.user();adminMembership(peerAdmin);
        var ready=new CountDownLatch(2);var start=new CountDownLatch(1);
        try(var workers=Executors.newFixedThreadPool(2)) {
            var first=workers.submit(()->redriveRacing(f.owner,versionTwo.id(),request(diagnostic,UUID.randomUUID()),ready,start));
            var second=workers.submit(()->redriveRacing(peerAdmin,versionTwo.id(),request(diagnostic,UUID.randomUUID()),ready,start));
            assertThat(ready.await(10,TimeUnit.SECONDS)).isTrue();start.countDown();
            var outcomes=List.of(first.get(20,TimeUnit.SECONDS),second.get(20,TimeUnit.SECONDS));
            assertThat(outcomes.stream().filter(outcome->outcome.result()!=null)).hasSize(1);
            assertThat(outcomes.stream().filter(outcome->outcome.failure()==Kind.CONFLICT)).hasSize(1);
        } finally { start.countDown(); }

        var active=jdbc.sql("SELECT id FROM stockrescue.inventory_outbox_redrive_attempt WHERE event_id=:event")
                .param("event",versionTwo.id()).query(UUID.class).single();
        assertThatThrownBy(()->jdbc.sql("UPDATE stockrescue.inventory_outbox_redrive_attempt SET reason='tampered' WHERE id=:id")
                .param("id",active).update()).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        var firstClaim=redrives.claimDue(UUID.randomUUID(),1,Duration.ofMillis(100)).getFirst();
        var currentClaimRef=new AtomicReference<InventoryOutboxRedriveRepository.RedriveLease>();
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(10)).untilAsserted(()->{
            var claims=redrives.claimDue(UUID.randomUUID(),1,Duration.ofSeconds(20));
            assertThat(claims).hasSize(1);
            assertThat(claims.getFirst().attempt().claimVersion()).isEqualTo(firstClaim.attempt().claimVersion()+1);
            currentClaimRef.set(claims.getFirst());
        });
        var currentClaim=currentClaimRef.get();
        assertThat(currentClaim.attempt().claimVersion()).isEqualTo(firstClaim.attempt().claimVersion()+1);
        assertThat(redrives.markPublished(firstClaim)).isFalse();
        assertThat(redrives.scheduleRetry(firstClaim,"BROKER_UNAVAILABLE",Duration.ofMillis(1))).isFalse();
        assertThat(redrives.scheduleRetry(currentClaim,"BROKER_UNAVAILABLE",Duration.ofMillis(1))).isTrue();
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
            relay.dispatchOnce();assertThat(redrivePublishedAt(currentClaim.attempt().generation(),versionTwo.id())).isNotNull();
        });
        await().atMost(Duration.ofSeconds(10)).untilAsserted(()->assertThat(inboxCount(versionTwo.id())).isEqualTo(1));
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org AND action='INVENTORY_OUTBOX_REDRIVE_REQUESTED' AND resource_id=:event")
                .param("org",f.org).param("event",versionTwo.id()).query(Long.class).single()).isEqualTo(1);
    }

    @Test void brokerAcknowledgementBeforeRedriveMarkerCanReplayWithoutApplyingStockTwice() throws Exception {
        var received=receive(4);
        var versionOne=outboxFor(received.positionId(),1);
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
            relay.dispatchOnce();assertThat(publishedAt(versionOne.id())).isNotNull();assertThat(inboxCount(versionOne.id())).isEqualTo(1);
        });
        service.recordSale(f.operator,f.org,f.store,change(received.positionId(),1));
        var versionTwo=outboxFor(received.positionId(),2);park(versionTwo);
        service.recordSale(f.operator,f.org,f.store,change(received.positionId(),1));
        var versionThree=outboxFor(received.positionId(),3);
        var diagnostic=parkedDiagnostic(versionTwo.id());
        redriveService.redrive(f.owner,f.org,f.store,versionTwo.id(),request(diagnostic,UUID.randomUUID()));
        var firstOwner=UUID.randomUUID();
        var firstClaim=redrives.claimDue(firstOwner,1,Duration.ofMillis(100)).getFirst();
        var replayEvent=eventCodec.fromOutbox(firstClaim.event(),firstClaim.source());
        var key=replayEvent.tenantId()+":"+replayEvent.aggregateType()+":"+replayEvent.aggregateId();
        var payload=eventCodec.encode(replayEvent);
        kafka.send(new ProducerRecord<>(inventoryTopic,key,payload)).get(12,TimeUnit.SECONDS);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(()->assertThat(inboxCount(versionTwo.id())).isEqualTo(1));
        assertThat(redrivePublishedAt(firstClaim.attempt().generation(),versionTwo.id())).isNull();
        var restartedClaimRef=new AtomicReference<InventoryOutboxRedriveRepository.RedriveLease>();
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(10)).untilAsserted(()->{
            var claims=redrives.claimDue(UUID.randomUUID(),1,Duration.ofSeconds(20));
            assertThat(claims).hasSize(1);
            assertThat(claims.getFirst().attempt().claimVersion()).isEqualTo(firstClaim.attempt().claimVersion()+1);
            restartedClaimRef.set(claims.getFirst());
        });
        var restartedClaim=restartedClaimRef.get();
        assertThat(restartedClaim.attempt().claimVersion()).isEqualTo(firstClaim.attempt().claimVersion()+1);
        assertThat(redrives.markPublished(firstClaim)).isFalse();
        assertThat(outbox.claimDue(UUID.randomUUID(),5,Duration.ofSeconds(20))).noneMatch(row->row.id().equals(versionThree.id()));
        kafka.send(new ProducerRecord<>(inventoryTopic,key,payload)).get(12,TimeUnit.SECONDS);
        assertThat(redrives.markPublished(restartedClaim)).isTrue();
        assertThat(inboxCount(versionTwo.id())).isEqualTo(1);
        assertThat(feedCount(versionTwo.id())).isEqualTo(1);
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
            relay.dispatchOnce();assertThat(publishedAt(versionThree.id())).isNotNull();
            assertThat(projectionVersion(received.positionId())).isEqualTo(3);
        });
        assertThat(snapshot(received).buckets().onHand()).isEqualTo(2);
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.stock_movement WHERE org_id=:org AND store_id=:store")
                .param("org",f.org).param("store",f.store).query(Long.class).single()).isEqualTo(3);
        assertThat(redrives.unresolvedParkedCount()).isZero();
    }

    @Test void eventRelayDeliversTheCommittedStockChangeToTheDerivedConsumerProjection() {
        var received=receive(4);
        var event=outboxFor(received.positionId(),1);
        var before=snapshot(received);
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
            relay.dispatchOnce();
            assertThat(publishedAt(event.id())).isNotNull();
            assertThat(inboxCount(event.id())).isEqualTo(1);
            assertThat(projectionVersion(received.positionId())).isEqualTo(1);
        });
        assertThat(feedCount(event.id())).isEqualTo(1);
        assertThat(snapshot(received)).isEqualTo(before);
        assertThat(jdbc.sql("SELECT change->>'unit' FROM stockrescue.inventory_change_feed WHERE event_id=:event")
                .param("event",event.id()).query(String.class).single()).isEqualTo("EA");
    }

    @Test void aCommittedGrantRevocationRejectsAWaitingCommandAndItsLaterReplay() throws Exception {
        var received=receive(2); var request=change(received.positionId(),1);
        service.recordSale(f.operator,f.org,f.store,request);
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        try(var workers=Executors.newFixedThreadPool(2)) {
            try {
                var revoked=workers.submit(()->withCorrelation(()->transactions.execute(status->{
                    staff.revokeGrant(f.owner,f.org,f.operatorMember,f.store,0,0,"Assignment ended");
                    entered.countDown();barrier(release);return true;
                })));
                assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();
                var waiting=workers.submit(()->withCorrelation(()->{
                    assertThatThrownBy(()->service.recordSale(f.operator,f.org,f.store,request)).isInstanceOf(OrganizationUnavailableException.class);return true;
                }));
                awaitLock("organization");release.countDown();assertThat(revoked.get(15,TimeUnit.SECONDS)).isTrue();assertThat(waiting.get(15,TimeUnit.SECONDS)).isTrue();
            } finally { release.countDown(); }
        }
        assertThatThrownBy(()->service.recordSale(f.operator,f.org,f.store,request)).isInstanceOf(OrganizationUnavailableException.class);
        assertThat(snapshot(received).buckets().onHand()).isEqualTo(1);assertThat(count("stock_movement")).isEqualTo(2);
    }

    @Test void aRecallCommittedWhileSaleWaitsInvalidatesTheEarlierAllowedReview() throws Exception {
        var received=receive(2);
        assertThat(safety.evaluate(f.owner,f.org,f.lot,f.store,null,f.location,FoodSafetyEvaluation.Operation.SALE).decision()).isEqualTo(FoodSafetyEvaluation.Decision.ALLOWED);
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        try(var workers=Executors.newFixedThreadPool(2)) {
            try {
                var recalled=workers.submit(()->withCorrelation(()->transactions.execute(status->{ recordRecall();entered.countDown();barrier(release);return true; })));
                assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();
                var waiting=workers.submit(()->attempt(()->service.recordSale(f.operator,f.org,f.store,change(received.positionId(),1))));
                awaitLock("manufacturer_lot"); release.countDown();assertThat(recalled.get(15,TimeUnit.SECONDS)).isTrue();
                assertThat(waiting.get(15,TimeUnit.SECONDS).failure).isEqualTo(Kind.LOT_NOT_ELIGIBLE);
            } finally { release.countDown(); }
        }
        assertThat(snapshot(received).buckets().onHand()).isEqualTo(2);assertThat(count("stock_movement")).isEqualTo(1);
    }

    @Test void storeRolesEnforceWriteOffAdjustmentAndReadBoundaries() {
        assertThat(access.permissions(f.owner,f.org).allStoreActions()).containsExactly(StoreAction.values());
        assertThat(access.permissions(f.manager,f.org).storeGrants().getFirst().actions()).containsExactly(
                StoreAction.READ_STORE,StoreAction.EDIT_STORE,StoreAction.MANAGE_STORAGE_ZONES,StoreAction.REGISTER_SOURCE_EVIDENCE,
                StoreAction.MANAGE_STORAGE_LOCATIONS,StoreAction.REGISTER_STORE_LOT,StoreAction.READ_INVENTORY,StoreAction.RECEIVE_STOCK,
                StoreAction.RESERVE_STOCK,StoreAction.RELEASE_RESERVATION,StoreAction.ADJUST_STOCK,StoreAction.WRITE_OFF_STOCK,
                StoreAction.QUARANTINE_STOCK,StoreAction.RECORD_SALE,StoreAction.READ_TRANSFERS,StoreAction.REQUEST_TRANSFER,
                StoreAction.APPROVE_TRANSFER,StoreAction.PICK_TRANSFER,StoreAction.DISPATCH_TRANSFER,StoreAction.CANCEL_TRANSFER,
                StoreAction.REQUEST_TRANSFER_RETURN,StoreAction.MANAGE_TRANSFER_DISCREPANCIES,
                StoreAction.MANAGE_INVENTORY_ALLOCATIONS,StoreAction.RECONCILE_INVENTORY,
                StoreAction.PREPARE_DATA_IMPORT,StoreAction.APPROVE_CUTOVER);
        assertThat(access.permissions(f.manager,f.org).storeGrants().getFirst().actions()).doesNotContain(StoreAction.REMEDIATE_INVENTORY);
        assertThat(access.permissions(f.operator,f.org).storeGrants().getFirst().actions()).containsExactly(
                StoreAction.READ_STORE,StoreAction.REGISTER_SOURCE_EVIDENCE,StoreAction.READ_INVENTORY,StoreAction.RECEIVE_STOCK,
                StoreAction.RESERVE_STOCK,StoreAction.RELEASE_RESERVATION,StoreAction.RECORD_SALE,StoreAction.READ_TRANSFERS,
                StoreAction.REQUEST_TRANSFER,StoreAction.PICK_TRANSFER,StoreAction.DISPATCH_TRANSFER,
                StoreAction.REQUEST_TRANSFER_RETURN,StoreAction.QUARANTINE_STOCK,StoreAction.PREPARE_DATA_IMPORT);
        assertThat(access.permissions(f.analyst,f.org).storeGrants().getFirst().actions())
                .containsExactly(StoreAction.READ_STORE,StoreAction.READ_INVENTORY,StoreAction.READ_TRANSFERS);
        var received=receive(4);
        assertThat(service.snapshot(f.analyst,f.org,f.store,received.positionId()).buckets().onHand()).isEqualTo(4);
        assertThatThrownBy(()->service.reserveStock(f.analyst,f.org,f.store,change(received.positionId(),1))).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->service.adjustStock(f.operator,f.org,f.store,change(received.positionId(),1))).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->service.writeOff(f.operator,f.org,f.store,new AllocationChange(change(received.positionId(),1),null))).isInstanceOf(AccessDeniedException.class);
        service.writeOff(f.manager,f.org,f.store,new AllocationChange(change(received.positionId(),1),null));
        assertThat(snapshot(received).buckets().onHand()).isEqualTo(3);
    }

    @Test void replayRechecksManagerAuthorityOverAnotherOperatorsReservation() {
        var received=receive(2);
        var reserved=service.reserveStock(f.operator,f.org,f.store,change(received.positionId(),1));
        var release=new AllocationChange(change(received.positionId(),1),reserved.allocationId());
        service.releaseReservation(f.manager,f.org,f.store,release);
        var membership=jdbc.sql("SELECT id FROM stockrescue.membership WHERE org_id=:org AND user_id=:user")
                .param("org",f.org).param("user",f.manager).query(UUID.class).single();
        staff.grant(f.owner,f.org,membership,f.store,com.stockrescue.access.application.EffectivePermissions.StoreRole.INVENTORY_OPERATOR,0,0L,"Assignment now covers routine operations");
        assertThatThrownBy(()->service.releaseReservation(f.manager,f.org,f.store,release)).isInstanceOf(AccessDeniedException.class);
        assertThat(count("stock_movement")).isEqualTo(3);
    }

    private Result receive(long quantity) { return service.receiveGoods(f.owner,f.org,f.store,receipt(f.reference(),quantity)); }
    private void insertPendingIntent(UUID actor,UUID membership,String subject) {
        jdbc.sql("""
                INSERT INTO stockrescue.inventory_command_intent
                    (id,org_id,store_id,actor_user_id,membership_id,operation,subject,request_id,payload_fingerprint,payload)
                VALUES (:id,:org,:store,:actor,:membership,'SALE',:subject,:request,:fingerprint,CAST('{}' AS jsonb))
                """).param("id",UUID.randomUUID()).param("org",f.org).param("store",f.store).param("actor",actor)
                .param("membership",membership).param("subject",subject).param("request",UUID.randomUUID())
                .param("fingerprint",new byte[32]).update();
    }
    private void park(InventoryOutboxRepository.OutboxEvent event) {
        var claim=outbox.claimDue(UUID.randomUUID(),5,Duration.ofSeconds(20)).stream()
                .filter(candidate->candidate.id().equals(event.id())).findFirst().orElseThrow();
        assertThat(outbox.park(claim,"OUTBOX_CONTRACT_INVALID")).isTrue();
    }
    private void publishClaim(InventoryOutboxRepository.OutboxEvent claim) throws Exception {
        var event=eventCodec.fromOutbox(claim);
        String key=event.tenantId()+":"+event.aggregateType()+":"+event.aggregateId();
        kafka.send(new ProducerRecord<>(inventoryTopic,key,eventCodec.encode(event))).get(10,TimeUnit.SECONDS);
    }
    private ParkedDiagnostic parkedDiagnostic(UUID eventId) {
        return redriveService.parked(f.owner,f.org,f.store,0,100).items().stream()
                .filter(item->item.eventId().equals(eventId)).findFirst().orElseThrow();
    }
    private RedriveResult redriveAndPublish(ParkedDiagnostic diagnostic) {
        var accepted=redriveService.redrive(f.owner,f.org,f.store,diagnostic.eventId(),request(diagnostic,UUID.randomUUID()));
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
            relay.dispatchOnce();assertThat(redrivePublishedAt(accepted.generation(),diagnostic.eventId())).isNotNull();
        });
        return accepted;
    }
    private static RedriveRequest request(ParkedDiagnostic diagnostic,UUID requestId) {
        return new RedriveRequest(requestId,diagnostic.originalClaimVersion(),diagnostic.originalAttemptCount(),
                diagnostic.sourceFingerprint(),"Reviewed immutable event replay","incident:inventory-42");
    }
    private UUID adminMembership(UUID user) {
        var member=UUID.randomUUID();
        sql("INSERT INTO stockrescue.membership(id,org_id,user_id,org_role) VALUES (?,?,?,'ORG_ADMIN')",member,f.org,user);
        return member;
    }
    private RedriveRace redriveRacing(UUID actor,UUID eventId,RedriveRequest request,CountDownLatch ready,CountDownLatch start) throws Exception {
        ready.countDown();barrier(start);
        return withCorrelation(()->{
            try { return new RedriveRace(redriveService.redrive(actor,f.org,f.store,eventId,request),null); }
            catch(InventoryFailure failure) { return new RedriveRace(null,failure.kind()); }
        });
    }
    private java.time.Instant redrivePublishedAt(long generation,UUID eventId) {
        return jdbc.sql("SELECT published_at FROM stockrescue.inventory_outbox_redrive_attempt WHERE event_id=:event AND generation=:generation")
                .param("event",eventId).param("generation",generation)
                .query((row,index)->row.getTimestamp(1)==null?null:row.getTimestamp(1).toInstant()).optional().orElse(null);
    }
    private long unhandledPublishedEventCount(List<UUID> organizations) {
        return jdbc.sql("""
                SELECT count(*) FROM stockrescue.inventory_outbox_delivery d
                WHERE d.org_id IN (:organizations)
                    AND (d.published_at IS NOT NULL OR EXISTS (SELECT 1 FROM stockrescue.inventory_outbox_redrive_attempt a
                        WHERE a.event_id=d.event_id AND a.published_at IS NOT NULL))
                    AND NOT EXISTS (SELECT 1 FROM stockrescue.inventory_inbox i WHERE i.event_id=d.event_id)
                    AND NOT EXISTS (SELECT 1 FROM stockrescue.inventory_consumer_parked_event p WHERE p.event_id=d.event_id)
                """).param("organizations",organizations).query(Long.class).single();
    }
    private List<String> unhandledPublishedEventDetails(List<UUID> organizations) {
        return jdbc.sql("""
                SELECT e.id||' position='||e.position_id||' version='||e.aggregate_version
                    ||' published='||d.published_at||' parked='||coalesce(d.parked_at::text,'null')
                    ||' error='||coalesce(d.last_error_code,'null')
                FROM stockrescue.inventory_outbox_delivery d
                JOIN stockrescue.inventory_outbox_event e ON e.id=d.event_id
                WHERE d.org_id IN (:organizations)
                    AND (d.published_at IS NOT NULL OR EXISTS (SELECT 1 FROM stockrescue.inventory_outbox_redrive_attempt a
                        WHERE a.event_id=d.event_id AND a.published_at IS NOT NULL))
                    AND NOT EXISTS (SELECT 1 FROM stockrescue.inventory_inbox i WHERE i.event_id=d.event_id)
                    AND NOT EXISTS (SELECT 1 FROM stockrescue.inventory_consumer_parked_event p WHERE p.event_id=d.event_id)
                ORDER BY e.id LIMIT 10
                """).param("organizations",organizations).query(String.class).list();
    }
    private long claimableUnpublishedEventCount(List<UUID> organizations) {
        return jdbc.sql("""
                SELECT count(*) FROM stockrescue.inventory_outbox_delivery d
                JOIN stockrescue.inventory_outbox_event e ON e.id=d.event_id
                WHERE d.org_id IN (:organizations)
                    AND d.published_at IS NULL AND d.parked_at IS NULL AND d.next_attempt_at<=clock_timestamp()
                    AND (d.lease_until IS NULL OR d.lease_until<=clock_timestamp())
                    AND NOT EXISTS (SELECT 1 FROM stockrescue.inventory_outbox_redrive_attempt a
                        WHERE a.event_id=d.event_id AND a.published_at IS NOT NULL)
                    AND NOT EXISTS (
                        SELECT 1 FROM stockrescue.inventory_outbox_event prior
                        JOIN stockrescue.inventory_outbox_delivery prior_delivery ON prior_delivery.event_id=prior.id
                        WHERE prior.org_id=e.org_id AND prior.store_id=e.store_id AND prior.position_id=e.position_id
                            AND prior.aggregate_version<e.aggregate_version AND prior_delivery.published_at IS NULL
                            AND NOT EXISTS (SELECT 1 FROM stockrescue.inventory_outbox_redrive_attempt ack
                                WHERE ack.event_id=prior.id AND ack.published_at IS NOT NULL)
                    )
                """).param("organizations",organizations).query(Long.class).single();
    }
    private void awaitRetryingRecord(String topic,int partition,long offset,double retriesBefore,double maximumRetries) {
        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(100)).untilAsserted(()->{
            assertThat(messagingMetrics.consumerRetryCount()-retriesBefore).isBetween(1d,maximumRetries);
            assertThat(messagingMetrics.failedRecords()).anySatisfy(failure->{
                assertThat(failure.topic()).isEqualTo(topic);
                assertThat(failure.partition()).isEqualTo(partition);
                assertThat(failure.offset()).isEqualTo(offset);
            });
        });
    }
    private InventoryOutboxRepository.OutboxEvent outboxFor(UUID position,long version) {
        UUID id=jdbc.sql("SELECT id FROM stockrescue.inventory_outbox_event WHERE org_id=:org AND position_id=:position AND aggregate_version=:version")
                .param("org",f.org).param("position",position).param("version",version).query(UUID.class).single();
        return outbox.find(id);
    }
    private long inboxCount(UUID event) {
        return jdbc.sql("SELECT count(*) FROM stockrescue.inventory_inbox WHERE event_id=:event").param("event",event).query(Long.class).single();
    }
    private long feedCount(UUID event) {
        return jdbc.sql("SELECT count(*) FROM stockrescue.inventory_change_feed WHERE event_id=:event").param("event",event).query(Long.class).single();
    }
    private long projectionVersion(UUID position) {
        return jdbc.sql("SELECT aggregate_version FROM stockrescue.inventory_change_projection WHERE consumer_name='inventory-change-projection-v1' AND org_id=:org AND store_id=:store AND position_id=:position")
                .param("org",f.org).param("store",f.store).param("position",position).query(Long.class).single();
    }
    private Map<UUID,RecordMetadata> captureOutboxMetadata() {
        var metadata=new ConcurrentHashMap<UUID,RecordMetadata>();
        doAnswer(invocation->{
            @SuppressWarnings("unchecked")
            var future=(CompletableFuture<SendResult<String,String>>)invocation.callRealMethod();
            future.thenAccept(sent->{
                UUID eventId=eventCodec.eventIdOrNull(sent.getProducerRecord().value());
                if(eventId!=null) metadata.put(eventId,sent.getRecordMetadata());
            });
            return future;
        }).when(kafka).send(org.mockito.ArgumentMatchers.any(ProducerRecord.class));
        return metadata;
    }
    private long directCommittedOffset(TopicPartition partition) throws Exception {
        try(var admin=AdminClient.create(Map.<String,Object>of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG,KAFKA.getBootstrapServers()))) {
            var offsets=admin.listConsumerGroupOffsets(inventoryConsumerGroup).partitionsToOffsetAndMetadata()
                    .get(10,TimeUnit.SECONDS);
            var committed=offsets.get(partition);
            return committed==null?-1:committed.offset();
        }
    }
    private long directEventCount(String table,UUID event) throws Exception {
        if(!List.of("inventory_inbox","inventory_change_feed").contains(table)) throw new IllegalArgumentException("Unexpected inventory table");
        try(var connection=java.sql.DriverManager.getConnection(POSTGRES.getJdbcUrl(),"stockrescue_app","test-app-password");
            var statement=connection.prepareStatement("SELECT count(*) FROM stockrescue."+table+" WHERE event_id=?")) {
            statement.setObject(1,event);
            try(var result=statement.executeQuery()) { result.next();return result.getLong(1); }
        }
    }
    private long directProjectionVersion(UUID position) throws Exception {
        try(var connection=java.sql.DriverManager.getConnection(POSTGRES.getJdbcUrl(),"stockrescue_app","test-app-password");
            var statement=connection.prepareStatement("SELECT aggregate_version FROM stockrescue.inventory_change_projection "
                    +"WHERE consumer_name='inventory-change-projection-v1' AND position_id=?")) {
            statement.setObject(1,position);
            try(var result=statement.executeQuery()) { return result.next()?result.getLong(1):0; }
        }
    }
    private long directParkedEventCount(String topic,int partition,long offset) throws Exception {
        try(var connection=java.sql.DriverManager.getConnection(POSTGRES.getJdbcUrl(),"stockrescue_app","test-app-password");
            var statement=connection.prepareStatement("SELECT count(*) FROM stockrescue.inventory_consumer_parked_event "
                    +"WHERE topic=? AND partition_id=? AND record_offset=?")) {
            statement.setString(1,topic);statement.setInt(2,partition);statement.setLong(3,offset);
            try(var result=statement.executeQuery()) { result.next();return result.getLong(1); }
        }
    }
    private java.time.Instant publishedAt(UUID event) {
        return jdbc.sql("SELECT published_at FROM stockrescue.inventory_outbox_delivery WHERE event_id=:event")
                .param("event",event).query((row,index)->row.getTimestamp(1)==null?null:row.getTimestamp(1).toInstant())
                .optional().orElse(null);
    }
    private int outboxAttempts(UUID event) {
        return jdbc.sql("SELECT attempt_count FROM stockrescue.inventory_outbox_delivery WHERE event_id=:event")
                .param("event",event).query(Integer.class).single();
    }
    private String lastDeliveryError(UUID event) {
        return jdbc.sql("SELECT last_error_code FROM stockrescue.inventory_outbox_delivery WHERE event_id=:event")
                .param("event",event).query(String.class).single();
    }
    private ReceiveGoods receipt(PositionReference reference,long quantity) {
        return new ReceiveGoods(UUID.randomUUID(),reference,quantity,"supplier:registered-1","DELIVERY",UUID.randomUUID().toString(),"1",NOW.minusSeconds(3600),"Counted physical delivery","signed-delivery-note");
    }
    private ReceiveGoodsDocument receiptDocument(UUID requestId,String document,List<ReceiveGoodsDocumentLine> lines) {
        return new ReceiveGoodsDocument(requestId,"supplier:registered-1","DELIVERY",document,NOW.minusSeconds(3600),
                "Counted physical delivery","signed-delivery-note",lines);
    }
    private ReceiveGoodsDocument scopedReceipt(UUID requestId,PositionReference position) {
        return receiptDocument(requestId,"DELIVERY-SCOPE",List.of(receiptDocumentLine("line-a",position,1,0)));
    }
    private ReceiveGoodsDocumentLine receiptDocumentLine(String reference,PositionReference position,long quantity,long expectedVersion) {
        return new ReceiveGoodsDocumentLine(reference,position,quantity,expectedVersion);
    }
    private StockChange change(UUID position,long quantity) { return new StockChange(UUID.randomUUID(),position,null,quantity,"Observed stock operation","operator-record"); }
    private com.stockrescue.inventory.domain.StockPosition snapshot(Result result) { return service.snapshot(f.owner,f.org,f.store,result.positionId()); }
    private void recordRecall() {
        long version=jdbc.sql("SELECT version FROM stockrescue.manufacturer_lot WHERE id=:id").param("id",f.lot).query(Long.class).single();
        lots.recordSafetyEvidence(f.owner,f.org,f.lot,UUID.randomUUID(),new LotSafetyEvidence(version,"Manufacturer recall notice",ManufacturerLot.RecallState.RECALLED,
                ManufacturerLot.DamageState.NOT_REPORTED,new EvidenceProvenance("Manufacturer notice","recall-document")));
    }
    private void reconstruct(Result result) {
        var position=snapshot(result);
        var totals=jdbc.sql("SELECT coalesce(sum(delta_on_hand),0)::bigint AS physical,coalesce(sum(delta_reserved),0)::bigint AS reserved,coalesce(sum(delta_quarantined),0)::bigint AS quarantine,coalesce(sum(delta_other_blocked),0)::bigint AS blocked FROM stockrescue.stock_movement_line WHERE org_id=:org AND store_id=:store AND position_id=:position")
                .param("org",f.org).param("store",f.store).param("position",result.positionId()).query((row,index)->new StockBuckets(row.getLong("physical"),row.getLong("reserved"),row.getLong("quarantine"),row.getLong("blocked"))).single();
        assertThat(totals).isEqualTo(position.buckets());
        assertThat(count("stock_movement_line")).isEqualTo(position.version());
        assertThat(jdbc.sql("SELECT coalesce(sum(remaining_quantity),0)::bigint FROM stockrescue.stock_allocation WHERE org_id=:org AND store_id=:store AND position_id=:position")
                .param("org",f.org).param("store",f.store).param("position",result.positionId()).query(Long.class).single())
                .isEqualTo(totals.reserved()+totals.quarantined()+totals.otherBlocked());
    }
    private void reconstructPosition(UUID positionId) {
        var position=service.snapshot(f.owner,f.org,f.store,positionId);
        var totals=jdbc.sql("SELECT coalesce(sum(delta_on_hand),0)::bigint AS physical,coalesce(sum(delta_reserved),0)::bigint AS reserved,coalesce(sum(delta_quarantined),0)::bigint AS quarantine,coalesce(sum(delta_other_blocked),0)::bigint AS blocked FROM stockrescue.stock_movement_line WHERE org_id=:org AND store_id=:store AND position_id=:position")
                .param("org",f.org).param("store",f.store).param("position",positionId)
                .query((row,index)->new StockBuckets(row.getLong("physical"),row.getLong("reserved"),row.getLong("quarantine"),row.getLong("blocked"))).single();
        assertThat(totals).isEqualTo(position.buckets());
        assertThat(jdbc.sql("SELECT count(*) FROM stockrescue.stock_movement_line WHERE org_id=:org AND store_id=:store AND position_id=:position")
                .param("org",f.org).param("store",f.store).param("position",positionId).query(Long.class).single()).isEqualTo(position.version());
        assertThat(jdbc.sql("SELECT coalesce(sum(remaining_quantity),0)::bigint FROM stockrescue.stock_allocation WHERE org_id=:org AND store_id=:store AND position_id=:position")
                .param("org",f.org).param("store",f.store).param("position",positionId).query(Long.class).single())
                .isEqualTo(totals.reserved()+totals.quarantined()+totals.otherBlocked());
    }
    private List<Long> effects() {
        return List.of(count("goods_receipt"),count("goods_receipt_line"),count("stock_movement"),count("stock_movement_line"),
                count("inventory_outbox_event"),count("inventory_command_receipt"),count("stock_position"),stockAudits());
    }
    private ReceiptAttempt receiveDocumentRacing(UUID actor,ReceiveGoodsDocument request,CountDownLatch ready,CountDownLatch start) throws Exception {
        ready.countDown();barrier(start);
        return withCorrelation(()->{
            try { return new ReceiptAttempt(service.receiveGoodsDocument(actor,f.org,f.store,request),null); }
            catch(InventoryFailure failure) { return new ReceiptAttempt(null,failure.kind()); }
        });
    }
    private long count(String table) { return jdbc.sql("SELECT count(*) FROM stockrescue."+table+" WHERE org_id=:org").param("org",f.org).query(Long.class).single(); }
    private long stockAudits() { return jdbc.sql("SELECT count(*) FROM stockrescue.audit_entry WHERE org_id=:org AND action LIKE 'STOCK_%'").param("org",f.org).query(Long.class).single(); }
    private void corruptProjection(UUID position,String column,long value) {
        assertThat(List.of("on_hand","reserved","quarantined","other_blocked")).contains(column);
        transactions.executeWithoutResult(status->{
            jdbc.sql("ALTER TABLE stockrescue.stock_position DISABLE TRIGGER stock_position_guard").update();
            try {
                jdbc.sql("UPDATE stockrescue.stock_position SET "+column+"=:value WHERE org_id=:org AND store_id=:store AND id=:position")
                        .param("value",value).param("org",f.org).param("store",f.store).param("position",position).update();
            } finally {
                jdbc.sql("ALTER TABLE stockrescue.stock_position ENABLE TRIGGER stock_position_guard").update();
            }
        });
    }
    private void sql(String query,Object... values) { var statement=jdbc.sql(query);for(int index=0;index<values.length;index++) statement.param(index+1,values[index]);statement.update(); }
    private void fails(Kind kind,Callable<?> work) { assertThatThrownBy(work::call).isInstanceOfSatisfying(InventoryFailure.class,error->assertThat(error.kind()).isEqualTo(kind)); }
    private Attempt attempt(Callable<Result> work) throws Exception {
        return withCorrelation(()->{ try { return new Attempt(work.call(),null); } catch(InventoryFailure failure) { return new Attempt(null,failure.kind()); } });
    }
    private PrepareAttempt prepareIntentRacing(InventoryCommandIntentService.PrepareRequest request,CountDownLatch ready,CountDownLatch start) throws Exception {
        ready.countDown();barrier(start);
        return withCorrelation(()->{ try { return new PrepareAttempt(commandIntents.prepare(f.owner,f.org,f.store,request),null); }
            catch(InventoryFailure failure) { return new PrepareAttempt(null,failure.kind()); } });
    }
    private static <T> T withCorrelation(Callable<T> work) throws Exception { try(var ignored=MDC.putCloseable("correlationId",UUID.randomUUID().toString())) { return work.call(); } }
    private List<Attempt> race(Callable<Result> first,Callable<Result> second) throws Exception {
        var ready=new CountDownLatch(2);var start=new CountDownLatch(1);
        try(var workers=Executors.newFixedThreadPool(2)) {
            var one=workers.submit(()->{ready.countDown();barrier(start);return attempt(first);});
            var two=workers.submit(()->{ready.countDown();barrier(start);return attempt(second);});
            assertThat(ready.await(10,TimeUnit.SECONDS)).isTrue();start.countDown();return List.of(one.get(20,TimeUnit.SECONDS),two.get(20,TimeUnit.SECONDS));
        } finally { start.countDown(); }
    }
    private static void barrier(CountDownLatch latch) {
        try { if(!latch.await(15,TimeUnit.SECONDS)) throw new IllegalStateException("Transaction barrier timed out"); }
        catch(InterruptedException error) { Thread.currentThread().interrupt();throw new IllegalStateException(error); }
    }
    private void awaitLock(String table) {
        await().atMost(Duration.ofSeconds(8)).untilAsserted(()->assertThat(jdbc.sql("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock' AND query LIKE :table")
                .param("table","%stockrescue."+table+"%").query(Long.class).single()).isPositive());
    }
    private record Attempt(Result result,Kind failure) {}
    private record PrepareAttempt(InventoryCommandIntentService.Summary summary,Kind failure) {}
    private record ReceiptAttempt(ReceiptDocumentSubmission submission,Kind failure) {}
    private record RedriveRace(RedriveResult result,Kind failure) {}

    private class Fixture {
        final UUID owner=user(),operator=user(),manager=user(),analyst=user(),peer=user(),foreign=user();
        final UUID org=UUID.randomUUID(),otherOrg=UUID.randomUUID(),store=UUID.randomUUID(),otherStore=UUID.randomUUID();
        final UUID ownerMember=UUID.randomUUID(),operatorMember=UUID.randomUUID(),zone=UUID.randomUUID(),otherZone=UUID.randomUUID();
        final UUID location=UUID.randomUUID(),otherLocation=UUID.randomUUID(),secondLocation=UUID.randomUUID(),product=UUID.randomUUID(),lot=UUID.randomUUID();
        Fixture() {
            sql("INSERT INTO stockrescue.organization(id,name,created_by_user_id) VALUES (?,'Inventory retailer',?),(?,'Foreign retailer',?)",org,owner,otherOrg,foreign);
            sql("INSERT INTO stockrescue.membership(id,org_id,user_id,org_role) VALUES (?,?,?,'ORG_ADMIN'),(?,?,?,'MEMBER'),(?,?,?,'ORG_ADMIN')",ownerMember,org,owner,operatorMember,org,operator,UUID.randomUUID(),otherOrg,foreign);
            sql("INSERT INTO stockrescue.store(id,org_id,code,name,zone_id) VALUES (?,?,'NORTH','North','UTC'),(?,?,'SOUTH','South','UTC')",store,org,otherStore,org);
            grant(operatorMember,store,"INVENTORY_OPERATOR");member(manager,"STORE_MANAGER");member(analyst,"READ_ONLY_ANALYST");member(peer,"INVENTORY_OPERATOR");
            sql("INSERT INTO stockrescue.storage_zone(id,org_id,store_id,name,temperature_class) VALUES (?,?,?,'Dry','AMBIENT'),(?,?,?,'Dry','AMBIENT')",zone,org,store,otherZone,org,otherStore);
            sql("INSERT INTO stockrescue.storage_location(id,org_id,store_id,zone_id,code,name) VALUES (?,?,?,?,'A-1','Dry shelf'),(?,?,?,?,'A-1','Dry shelf'),(?,?,?,?,'A-2','Dry shelf')",location,org,store,zone,otherLocation,org,otherStore,otherZone,secondLocation,org,store,zone);
            sql("INSERT INTO stockrescue.product(id,org_id,sku,name,base_unit,temperature_class,category) VALUES (?,?,'BREAD','Packaged bread','EA','AMBIENT','BAKERY')",product,org);
            classification.confirm(owner,org,product,new FoodSafetyProductClassificationConfirmationSubmission(UUID.randomUUID(),0,ProductCategory.BAKERY,TemperatureClass.AMBIENT,
                    ProductProfile.PACKAGED_SHELF_STABLE_DRY_BAKERY,SourceType.ORIGINAL_PACKAGE,"package:label","Reviewed original package"));
            sql("""
                    INSERT INTO stockrescue.manufacturer_lot(id,org_id,product_id,lot_code,identity_state,manufacturer_identity_key,manufacturer_source,
                        manufacturer_reference,confirmed_by_membership_id,confirmed_at,labeled_value,date_marking_type,date_precision,marking_source,marking_reference,
                        recall_state,damage_state,status_source,status_reference)
                    VALUES (?,?,?,'BREAD-LOT','CONFIRMED','maker:registered-1','Manufacturer register','register-record',?,clock_timestamp(),
                        '2027-04-30','USE_BY','DAY','Original package','label-photo','NOT_REPORTED','NOT_REPORTED','Manufacturer notice','notice-record')
                    """,lot,org,product,ownerMember);
            assertThat(safety.evaluate(owner,org,lot,store,null,location,FoodSafetyEvaluation.Operation.SALE).decision()).isEqualTo(FoodSafetyEvaluation.Decision.ALLOWED);
        }
        UUID user() { var id=UUID.randomUUID();sql("INSERT INTO stockrescue.user_account(id,email_display) VALUES (?,?)",id,id+"@example.test");return id; }
        void grant(UUID member,UUID targetStore,String role) { sql("INSERT INTO stockrescue.store_grant(id,org_id,membership_id,store_id,role) VALUES (?,?,?,?,?)",UUID.randomUUID(),org,member,targetStore,role); }
        void member(UUID user,String role) { var id=UUID.randomUUID();sql("INSERT INTO stockrescue.membership(id,org_id,user_id,org_role) VALUES (?,?,?,'MEMBER')",id,org,user);grant(id,store,role); }
        PositionReference reference() { return new PositionReference(location,product,lot); }
        PositionReference secondEligibleReference() {
            UUID anotherProduct=UUID.randomUUID(),anotherLot=UUID.randomUUID();
            sql("INSERT INTO stockrescue.product(id,org_id,sku,name,base_unit,temperature_class,category) VALUES (?,?,?,'Packaged biscuits','EA','AMBIENT','BAKERY')",
                    anotherProduct,org,"BISCUITS-"+anotherProduct);
            classification.confirm(owner,org,anotherProduct,new FoodSafetyProductClassificationConfirmationSubmission(UUID.randomUUID(),0,
                    ProductCategory.BAKERY,TemperatureClass.AMBIENT,ProductProfile.PACKAGED_SHELF_STABLE_DRY_BAKERY,
                    SourceType.ORIGINAL_PACKAGE,"package:biscuits-label","Reviewed original package"));
            sql("""
                    INSERT INTO stockrescue.manufacturer_lot(id,org_id,product_id,lot_code,identity_state,manufacturer_identity_key,manufacturer_source,
                        manufacturer_reference,confirmed_by_membership_id,confirmed_at,labeled_value,date_marking_type,date_precision,marking_source,marking_reference,
                        recall_state,damage_state,status_source,status_reference)
                    VALUES (?,?,?,'BISCUIT-LOT','CONFIRMED','maker:registered-2','Manufacturer register','register-record',?,clock_timestamp(),
                        '2027-04-30','USE_BY','DAY','Original package','label-photo','NOT_REPORTED','NOT_REPORTED','Manufacturer notice','notice-record')
                    """,anotherLot,org,anotherProduct,ownerMember);
            return new PositionReference(location,anotherProduct,anotherLot);
        }
    }
    @TestConfiguration static class TimeConfiguration { @Bean @Primary TestClock inventoryTestClock() { return new TestClock(); } }
    static final class TestClock extends Clock {
        private final AtomicReference<Instant> value=new AtomicReference<>(NOW);
        void set(Instant instant) { value.set(instant); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(),zone); }
        @Override public Instant instant() { return value.get(); }
    }
}
