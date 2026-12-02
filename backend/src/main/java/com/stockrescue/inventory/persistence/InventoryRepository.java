package com.stockrescue.inventory.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.UUID;
import java.util.List;
import java.time.Instant;

import com.stockrescue.inventory.domain.InventoryWriteConflict;
import com.stockrescue.inventory.domain.InventoryFailure;
import com.stockrescue.inventory.domain.InventoryOperation;
import com.stockrescue.platform.correlation.CorrelationIds;
import com.stockrescue.access.application.OrganizationUnavailableException;
import com.stockrescue.inventory.domain.StockBuckets;
import com.stockrescue.inventory.domain.StockPosition;
import com.stockrescue.inventory.domain.StockPosition.Initialization;
import com.stockrescue.inventory.domain.StockPosition.Trust;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

/** Transaction primitives. Application commands must authorize before taking inventory locks. */
@Repository
public class InventoryRepository {
    public record CommandReceipt(UUID id, UUID organizationId, UUID storeId, UUID actorId, UUID membershipId,
            InventoryOperation operation, UUID requestId, byte[] payloadDigest, String outcome) {
        public CommandReceipt { payloadDigest = payloadDigest.clone(); }
        @Override public byte[] payloadDigest() { return payloadDigest.clone(); }
    }

    private final JdbcClient jdbc;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper json;

    public InventoryRepository(JdbcClient jdbc, JdbcTemplate jdbcTemplate, ObjectMapper json) {
        this.jdbc=jdbc;this.jdbcTemplate=jdbcTemplate;this.json=json;
    }

    public Instant databaseTime() {
        return jdbc.sql("SELECT clock_timestamp() AS database_time")
                .query((row, index) -> row.getTimestamp("database_time").toInstant()).single();
    }

    public record Allocation(UUID id,UUID positionId,String bucket,UUID ownerId,long remaining,String state,long version) {}
    public record Movement(UUID id,InventoryOperation operation,long positionVersion,StockBuckets.Delta delta,String reason,String evidenceReference,Instant recordedAt) {}
    public record PositionIdentity(UUID locationId,UUID productId,UUID lotId) { }
    public record OpeningPositionInput(UUID id,UUID locationId,UUID productId,UUID lotId) { }
    public record ReceiptLine(UUID positionId,String documentLineReference,long quantity,boolean quarantine) { }
    private record LotLock(UUID id,UUID productId,boolean active) { }

    public void lockRequest(UUID org,UUID actor,InventoryOperation operation,UUID request) {
        requireWriteTransaction();
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key,0))")
                .param("key",org+":"+actor+":"+operation+":"+request).query((row,index)->true).single();
    }

    /** Shared store lock keeps a reconciliation's store-wide position set stable without serializing stock commands. */
    public void lockStoreForWrite(UUID org,UUID store) {
        requireWriteTransaction();
        jdbc.sql("SELECT pg_advisory_xact_lock_shared(hashtextextended(:key,0))")
                .param("key","inventory-store:"+org+":"+store).query((row,index)->true).single();
    }

    /** Exclusive counterpart to stock commands' shared lock; acquired after current store authorization. */
    public void lockStoreForReconciliation(UUID org,UUID store) {
        requireWriteTransaction();
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key,0))")
                .param("key","inventory-store:"+org+":"+store).query((row,index)->true).single();
    }

    /** Locks the parent identity after the exclusive store advisory lock and before opening checks. */
    public void lockOpeningStore(UUID org,UUID store) {
        requireWriteTransaction();
        jdbc.sql("SELECT id FROM stockrescue.store WHERE org_id=:org AND id=:store AND active AND import_onboarding FOR UPDATE")
                .param("org",org).param("store",store).query(UUID.class).optional()
                .orElseThrow(OrganizationUnavailableException::new);
    }

    /** Final database-backed eligibility check; all store inventory writers use the opposing shared lock. */
    public boolean openingStoreEligible(UUID actor,UUID org,UUID store,UUID run,UUID manifest,UUID approval,
            byte[] previewDigest,byte[] scopeDigest,String timezone) {
        requireWriteTransaction();
        return jdbc.sql("""
                SELECT s.zone_id=:timezone
                  AND EXISTS (SELECT 1 FROM stockrescue.data_import_run r
                    WHERE r.org_id=:org AND r.id=:run AND r.store_id=:store AND r.dataset_type='OPENING_STOCK'
                      AND r.status='COMMITTING' AND r.preview_digest=:preview)
                  AND EXISTS (SELECT 1 FROM stockrescue.data_import_manifest m
                    JOIN stockrescue.data_import_cutover_approval a ON a.org_id=m.org_id AND a.run_id=m.run_id
                      AND a.manifest_id=m.id AND a.preview_digest=m.preview_digest AND a.scope_digest=m.scope_digest
                    WHERE m.org_id=:org AND m.run_id=:run AND m.store_id=:store AND m.id=:manifest
                      AND m.preview_digest=:preview AND m.scope_digest=:scope AND m.store_timezone=:timezone
                      AND m.complete_physical_scope AND a.id=:approval AND a.approved_by_user_id=:actor AND a.confirmed)
                  AND NOT EXISTS (SELECT 1 FROM stockrescue.stock_position p WHERE p.org_id=:org AND p.store_id=:store)
                  AND NOT EXISTS (SELECT 1 FROM stockrescue.stock_movement m WHERE m.org_id=:org AND m.store_id=:store)
                  AND NOT EXISTS (SELECT 1 FROM stockrescue.inventory_command_receipt c WHERE c.org_id=:org AND c.store_id=:store)
                  AND NOT EXISTS (SELECT 1 FROM stockrescue.transfer_order t WHERE t.org_id=:org
                    AND (t.source_store_id=:store OR t.destination_store_id=:store))
                  AND NOT EXISTS (SELECT 1 FROM stockrescue.inventory_command_intent i
                    WHERE i.org_id=:org AND i.store_id=:store AND i.state='PENDING')
                  AND NOT EXISTS (SELECT 1 FROM stockrescue.transfer_command_intent i
                    JOIN stockrescue.transfer_order t ON t.org_id=i.org_id AND t.id=i.transfer_id
                    WHERE i.org_id=:org AND i.state IN ('PREPARED','SUBMITTED')
                      AND (t.source_store_id=:store OR t.destination_store_id=:store))
                  AND NOT EXISTS (SELECT 1 FROM stockrescue.data_import_cutover_activation c
                    WHERE c.org_id=:org AND c.store_id=:store)
                FROM stockrescue.store s WHERE s.org_id=:org AND s.id=:store AND s.active AND s.import_onboarding
                """)
                .param("actor",actor).param("org",org).param("store",store).param("run",run)
                .param("manifest",manifest).param("approval",approval)
                .param("preview",previewDigest).param("scope",scopeDigest).param("timezone",timezone)
                .query(Boolean.class).optional().orElse(false);
    }

    public void lockReceiptDocument(UUID org,String supplier,String type,String document) {
        requireWriteTransaction();
        String key="inventory-receipt-document:"+org+":"+supplier.length()+":"+supplier+":"+type.length()+":"+type+":"+document.length()+":"+document;
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key,0))")
                .param("key",key).query((row,index)->true).single();
    }

    public boolean receiptDocumentExists(UUID org,String supplier,String type,String document) {
        return jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM stockrescue.goods_receipt
                    WHERE org_id=:org AND supplier_key=:supplier AND document_type=:type AND document_reference=:document)
                """).param("org",org).param("supplier",supplier).param("type",type).param("document",document)
                .query(Boolean.class).single();
    }

    /** Store authority is locked first; catalog writers use product then lot in the same order. */
    public void lockActiveContext(UUID org,UUID store,UUID location,UUID product,UUID lot) {
        lockActiveContexts(org,store,List.of(new PositionIdentity(location,product,lot)));
    }

    /** Lock every mutable catalogue context in a stable product, lot, then location order. */
    public void lockActiveContexts(UUID org,UUID store,Collection<PositionIdentity> requested) {
        lockContexts(org,store,requested,false);
    }

    /** Physical settlement locks even archived contexts so all such stock is recorded in quarantine. */
    public void lockTransferSettlementContexts(UUID org,UUID store,Collection<PositionIdentity> requested) {
        lockContexts(org,store,requested,true);
    }

    private void lockContexts(UUID org,UUID store,Collection<PositionIdentity> requested,boolean allowArchivedContext) {
        requireWriteTransaction();
        var contexts=requested.stream().distinct().sorted(Comparator.comparing(PositionIdentity::productId)
                .thenComparing(PositionIdentity::lotId).thenComparing(PositionIdentity::locationId)).toList();
        if(contexts.isEmpty() || contexts.stream().anyMatch(context->context.locationId()==null
                || context.productId()==null || context.lotId()==null)) throw new IllegalArgumentException("Inventory position contexts are required");

        var products=contexts.stream().map(PositionIdentity::productId).distinct().sorted().toList();
        var lockedProducts=jdbc.sql("SELECT id,active FROM stockrescue.product WHERE org_id=:org AND id IN (:ids) ORDER BY id FOR SHARE")
                .param("org",org).param("ids",products).query((row,index)->Map.entry(row.getObject("id",UUID.class),row.getBoolean("active"))).list();
        if(lockedProducts.size()!=products.size()) throw new OrganizationUnavailableException();
        if(!allowArchivedContext && lockedProducts.stream().anyMatch(product->!product.getValue())) throw new InventoryFailure(InventoryFailure.Kind.INACTIVE);

        var productsByLot=new HashMap<UUID,UUID>();
        for(var context:contexts) {
            UUID previous=productsByLot.putIfAbsent(context.lotId(),context.productId());
            if(previous!=null && !previous.equals(context.productId())) throw new OrganizationUnavailableException();
        }
        var lots=productsByLot.keySet().stream().sorted().toList();
        var lockedLots=jdbc.sql("SELECT id,product_id,active FROM stockrescue.manufacturer_lot WHERE org_id=:org AND id IN (:ids) ORDER BY id FOR SHARE")
                .param("org",org).param("ids",lots).query((row,index)->new LotLock(row.getObject("id",UUID.class),
                        row.getObject("product_id",UUID.class),row.getBoolean("active"))).list();
        if(lockedLots.size()!=lots.size() || lockedLots.stream().anyMatch(lot->!lot.productId().equals(productsByLot.get(lot.id()))))
            throw new OrganizationUnavailableException();
        if(!allowArchivedContext && lockedLots.stream().anyMatch(lot->!lot.active()))
            throw new InventoryFailure(InventoryFailure.Kind.INACTIVE);

        var locations=contexts.stream().map(PositionIdentity::locationId).distinct().sorted().toList();
        var lockedLocations=jdbc.sql("""
                SELECT l.id,l.active AND z.active AS active FROM stockrescue.storage_location l
                JOIN stockrescue.storage_zone z ON z.org_id=l.org_id AND z.store_id=l.store_id AND z.id=l.zone_id
                WHERE l.org_id=:org AND l.store_id=:store AND l.id IN (:ids) ORDER BY l.id FOR SHARE OF l,z
                """).param("org",org).param("store",store).param("ids",locations)
                .query((row,index)->Map.entry(row.getObject("id",UUID.class),row.getBoolean("active"))).list();
        if(lockedLocations.size()!=locations.size()) throw new OrganizationUnavailableException();
        if(!allowArchivedContext && lockedLocations.stream().anyMatch(location->!location.getValue())) throw new InventoryFailure(InventoryFailure.Kind.INACTIVE);
    }

    public Optional<StockPosition> positionByIdentity(UUID org,UUID store,UUID location,UUID lot) {
        return jdbc.sql("SELECT * FROM stockrescue.stock_position WHERE org_id=:org AND store_id=:store AND location_id=:location AND lot_id=:lot")
                .param("org",org).param("store",store).param("location",location).param("lot",lot).query((row,index)->position(row)).optional();
    }

    public List<StockPosition> positions(UUID org,UUID store,UUID lot,int offset,int limit) {
        return positions(org,store,null,lot,null,offset,limit);
    }

    public List<StockPosition> positions(UUID org,UUID store,UUID product,UUID lot,UUID location,int offset,int limit) {
        return jdbc.sql("""
                SELECT * FROM stockrescue.stock_position WHERE org_id=:org AND store_id=:store
                    AND (CAST(:product AS uuid) IS NULL OR product_id=:product)
                    AND (CAST(:lot AS uuid) IS NULL OR lot_id=:lot)
                    AND (CAST(:location AS uuid) IS NULL OR location_id=:location)
                ORDER BY product_id,lot_id,location_id,id LIMIT :limit OFFSET :offset
                """).param("org",org).param("store",store).param("product",product,java.sql.Types.OTHER)
                .param("lot",lot,java.sql.Types.OTHER).param("location",location,java.sql.Types.OTHER)
                .param("offset",offset).param("limit",limit).query((row,index)->position(row)).list();
    }

    public List<Allocation> allocations(UUID org,UUID store,UUID position,int offset,int limit) {
        return jdbc.sql("""
                SELECT id,position_id,bucket,owner_user_id,remaining_quantity,state,version
                FROM stockrescue.stock_allocation WHERE org_id=:org AND store_id=:store AND position_id=:position
                ORDER BY bucket,id LIMIT :limit OFFSET :offset
                """).param("org",org).param("store",store).param("position",position).param("offset",offset).param("limit",limit)
                .query((row,index)->new Allocation(row.getObject("id",UUID.class),row.getObject("position_id",UUID.class),
                        row.getString("bucket"),row.getObject("owner_user_id",UUID.class),row.getLong("remaining_quantity"),
                        row.getString("state"),row.getLong("version"))).list();
    }

    public List<StockPosition> lockPositionsForReconciliation(UUID org,UUID store) {
        requireWriteTransaction();
        return jdbc.sql("SELECT * FROM stockrescue.stock_position WHERE org_id=:org AND store_id=:store ORDER BY id FOR UPDATE")
                .param("org",org).param("store",store).query((row,index)->position(row)).list();
    }

    public List<StockPosition> lockPositions(UUID org,UUID store,List<UUID> positionIds) {
        requireWriteTransaction();
        var distinct=new HashSet<>(positionIds);
        if(distinct.isEmpty() || distinct.contains(null)) throw new IllegalArgumentException("Position locks are required");
        var locked=jdbc.sql("""
                SELECT * FROM stockrescue.stock_position WHERE org_id=:org AND store_id=:store AND id IN (:ids)
                ORDER BY product_id,lot_id,location_id,id FOR UPDATE
                """).param("org",org).param("store",store).param("ids",distinct.stream().sorted().toList())
                .query((row,index)->position(row)).list();
        if(locked.size()!=distinct.size()) throw new OrganizationUnavailableException();
        return locked;
    }

    public List<Movement> history(UUID org,UUID store,UUID position,long afterVersion,int limit) {
        return jdbc.sql("""
                SELECT m.id,m.operation,l.position_version,l.delta_on_hand,l.delta_reserved,l.delta_quarantined,l.delta_other_blocked,
                    m.reason,m.evidence_reference,m.recorded_at FROM stockrescue.stock_movement_line l
                JOIN stockrescue.stock_movement m ON m.org_id=l.org_id AND m.store_id=l.store_id AND m.id=l.movement_id
                WHERE l.org_id=:org AND l.store_id=:store AND l.position_id=:position AND l.position_version>:after
                ORDER BY l.position_version LIMIT :limit
                """).param("org",org).param("store",store).param("position",position).param("after",afterVersion).param("limit",limit)
                .query((row,index)->new Movement(row.getObject("id",UUID.class),InventoryOperation.valueOf(row.getString("operation")),row.getLong("position_version"),
                        new StockBuckets.Delta(row.getLong("delta_on_hand"),row.getLong("delta_reserved"),row.getLong("delta_quarantined"),row.getLong("delta_other_blocked")),
                        row.getString("reason"),row.getString("evidence_reference"),row.getTimestamp("recorded_at").toInstant())).list();
    }

    public Optional<Allocation> allocation(UUID org,UUID store,UUID position,UUID id) {
        requireWriteTransaction();
        return jdbc.sql("SELECT * FROM stockrescue.stock_allocation WHERE org_id=:org AND store_id=:store AND position_id=:position AND id=:id FOR UPDATE")
                .param("org",org).param("store",store).param("position",position).param("id",id)
                .query((row,index)->new Allocation(id,position,row.getString("bucket"),row.getObject("owner_user_id",UUID.class),
                        row.getLong("remaining_quantity"),row.getString("state"),row.getLong("version"))).optional();
    }

    public boolean isTransferLinkedAllocation(UUID org,UUID store,UUID position,UUID allocationId) {
        requireWriteTransaction();
        return jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM stockrescue.transfer_line
                    WHERE org_id=:org AND source_store_id=:store AND source_position_id=:position
                        AND reservation_allocation_id=:allocation)
                """).param("org",org).param("store",store).param("position",position).param("allocation",allocationId)
                .query(Boolean.class).single();
    }

    public boolean transferAllocationMatches(UUID org,UUID store,UUID transferId,UUID lineId,
            UUID position,UUID allocationId) {
        requireWriteTransaction();
        return jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM stockrescue.transfer_line
                    WHERE org_id=:org AND source_store_id=:store AND transfer_id=:transfer AND id=:line
                        AND source_position_id=:position AND reservation_allocation_id=:allocation
                        AND reservation_bucket='RESERVED')
                """).param("org",org).param("store",store).param("transfer",transferId).param("line",lineId)
                .param("position",position).param("allocation",allocationId).query(Boolean.class).single();
    }

    public void openAllocation(UUID org,UUID store,UUID position,UUID id,String bucket,UUID owner,UUID membership,long quantity,UUID movement) {
        requireWriteTransaction();
        jdbc.sql("""
                INSERT INTO stockrescue.stock_allocation(id,org_id,store_id,position_id,bucket,owner_user_id,owner_membership_id,
                    initial_quantity,remaining_quantity,state) VALUES (:id,:org,:store,:position,:bucket,:owner,:member,:quantity,:quantity,'ACTIVE')
                """).param("id",id).param("org",org).param("store",store).param("position",position).param("bucket",bucket)
                .param("owner",owner).param("member",membership).param("quantity",quantity).update();
        appendAllocationTransition(org,store,id,position,bucket,movement,0,0,quantity,"ACTIVE","CREATE");
    }

    public void reduceAllocation(UUID org,UUID store,Allocation allocation,long quantity,String transition,UUID movement) {
        requireWriteTransaction();
        long remaining=allocation.remaining()-quantity;
        String state=remaining>0?"ACTIVE":switch(transition) { case "RELEASE"->"RELEASED"; case "WRITE_OFF"->"WRITTEN_OFF"; case "CONSUME"->"CONSUMED"; default->throw new IllegalArgumentException(); };
        long version=Math.incrementExact(allocation.version());
        int changed=jdbc.sql("""
                UPDATE stockrescue.stock_allocation SET remaining_quantity=:remaining,state=:state,version=:version
                WHERE org_id=:org AND store_id=:store AND id=:id AND version=:expected AND state='ACTIVE'
                """).param("remaining",remaining).param("state",state).param("version",version).param("org",org).param("store",store)
                .param("id",allocation.id()).param("expected",allocation.version()).update();
        if(changed!=1) throw new InventoryWriteConflict();
        appendAllocationTransition(org,store,allocation.id(),allocation.positionId(),allocation.bucket(),movement,version,allocation.remaining(),remaining,state,transition);
    }

    private void appendAllocationTransition(UUID org,UUID store,UUID id,UUID position,String bucket,UUID movement,long version,long before,long after,String state,String transition) {
        jdbc.sql("""
                INSERT INTO stockrescue.stock_allocation_transition(org_id,store_id,allocation_id,position_id,bucket,movement_id,version,
                    remaining_before,remaining_after,state_after,transition) VALUES (:org,:store,:id,:position,:bucket,:movement,:version,:before,:after,:state,:transition)
                """).param("org",org).param("store",store).param("id",id).param("position",position).param("bucket",bucket)
                .param("movement",movement).param("version",version).param("before",before).param("after",after).param("state",state).param("transition",transition).update();
    }

    public void recordReceipt(UUID id,UUID org,UUID store,UUID movement,UUID position,String supplier,String type,String document,String line,Instant receivedAt,long quantity,boolean quarantine) {
        recordReceiptDocument(id,org,store,movement,supplier,type,document,receivedAt,
                List.of(new ReceiptLine(position,line,quantity,quarantine)));
    }

    public void recordReceiptDocument(UUID id,UUID org,UUID store,UUID movement,String supplier,String type,String document,
            Instant receivedAt,List<ReceiptLine> lines) {
        requireWriteTransaction();
        int changed=jdbc.sql("""
                INSERT INTO stockrescue.goods_receipt(id,org_id,store_id,movement_id,supplier_key,document_type,document_reference,physical_receipt_at)
                VALUES (:id,:org,:store,:movement,:supplier,:type,:document,:received)
                ON CONFLICT (org_id,supplier_key,document_type,document_reference) DO NOTHING
                """).param("id",id).param("org",org).param("store",store).param("movement",movement).param("supplier",supplier).param("type",type)
                .param("document",document).param("received",java.sql.Timestamp.from(receivedAt)).update();
        if (changed!=1) throw new InventoryFailure(InventoryFailure.Kind.DOCUMENT_ALREADY_RECEIVED);
        for(var line:lines) {
            jdbc.sql("""
                    INSERT INTO stockrescue.goods_receipt_line(org_id,store_id,receipt_id,movement_id,position_id,document_line_reference,quantity,disposition)
                    VALUES (:org,:store,:id,:movement,:position,:line,:quantity,:disposition)
                    """).param("org",org).param("store",store).param("id",id).param("movement",movement)
                    .param("position",line.positionId()).param("line",line.documentLineReference()).param("quantity",line.quantity())
                    .param("disposition",line.quarantine()?"QUARANTINED":"AVAILABLE").update();
        }
    }

    public Map<String,Long> receiptLineQuantities(UUID org,UUID store,UUID receipt) {
        var quantities=new HashMap<String,Long>();
        jdbc.sql("SELECT document_line_reference,quantity FROM stockrescue.goods_receipt_line WHERE org_id=:org AND store_id=:store AND receipt_id=:receipt")
                .param("org",org).param("store",store).param("receipt",receipt)
                .query((row,index)->Map.entry(row.getString("document_line_reference"),row.getLong("quantity")))
                .list().forEach(line->quantities.put(line.getKey(),line.getValue()));
        return Map.copyOf(quantities);
    }

    public Optional<StockPosition> position(UUID org, UUID store, UUID id, boolean lock) {
        if (lock) requireWriteTransaction();
        return jdbc.sql("SELECT * FROM stockrescue.stock_position WHERE org_id=:org AND store_id=:store AND id=:id"
                +(lock ? " FOR UPDATE" : ""))
                .param("org",org).param("store",store).param("id",id).query((row,index)->position(row)).optional();
    }

    public StockPosition createPosition(UUID id, UUID org, UUID store, UUID location, UUID product, UUID lot) {
        requireWriteTransaction();
        jdbc.sql("""
                INSERT INTO stockrescue.stock_position(id,org_id,store_id,location_id,product_id,lot_id)
                VALUES (:id,:org,:store,:location,:product,:lot)
                ON CONFLICT (org_id,store_id,location_id,lot_id) DO NOTHING
                """).param("id",id).param("org",org).param("store",store).param("location",location)
                .param("product",product).param("lot",lot).update();
        return positionByIdentity(org,store,location,lot).orElseThrow();
    }

    /** Inserts the unique positions of one approved opening without one readback query per row. */
    public List<StockPosition> createOpeningPositions(UUID org, UUID store, List<OpeningPositionInput> requested) {
        requireWriteTransaction();
        if(requested==null || requested.isEmpty() || requested.stream().anyMatch(input -> input==null
                || input.id()==null || input.locationId()==null || input.productId()==null || input.lotId()==null))
            throw new IllegalArgumentException("Opening position identities are required");
        for(int start=0;start<requested.size();start+=500) {
            var batch=requested.subList(start,Math.min(start+500,requested.size()));
            int[][] inserted=jdbcTemplate.batchUpdate("""
                    INSERT INTO stockrescue.stock_position(id,org_id,store_id,location_id,product_id,lot_id)
                    VALUES (?,?,?,?,?,?)
                    """,batch,batch.size(),(statement,input)->{
                statement.setObject(1,input.id());statement.setObject(2,org);statement.setObject(3,store);
                statement.setObject(4,input.locationId());statement.setObject(5,input.productId());statement.setObject(6,input.lotId());
            });
            if(hasFailedBatch(inserted)) throw new InventoryWriteConflict();
        }
        return requested.stream().map(input->new StockPosition(input.id(),org,store,input.locationId(),input.productId(),
                input.lotId(),Initialization.NOT_INITIALIZED,Trust.UNVERIFIED,StockBuckets.ZERO,0)).toList();
    }

    /** Posts all opening movement lines and their per-position outbox events in bounded JDBC batches. */
    public void postOpeningLines(UUID org,UUID store,UUID movement,List<StockPosition> positions,List<Long> quantities) {
        requireWriteTransaction();
        if(positions==null || quantities==null || positions.isEmpty() || positions.size()!=quantities.size()
                || positions.stream().anyMatch(position->position==null || position.version()!=0
                        || position.initialization()!=Initialization.NOT_INITIALIZED)
                || quantities.stream().anyMatch(quantity->quantity==null || quantity<0))
            throw new IllegalArgumentException("Opening movement lines are invalid");
        var recordedAt=jdbc.sql("SELECT recorded_at FROM stockrescue.stock_movement WHERE org_id=:org AND store_id=:store AND id=:id")
                .param("org",org).param("store",store).param("id",movement)
                .query((row,index)->row.getTimestamp(1).toInstant()).single();
        String correlationId=CorrelationIds.requireValidOrNull(MDC.get("correlationId"));
        for(int start=0;start<positions.size();start+=500) {
            int end=Math.min(start+500,positions.size());
            var lineBatch=new java.util.ArrayList<OpeningMovementLine>(end-start);
            for(int index=start;index<end;index++) lineBatch.add(new OpeningMovementLine(positions.get(index),quantities.get(index)));
            int[][] linesInserted=jdbcTemplate.batchUpdate("""
                    INSERT INTO stockrescue.stock_movement_line(org_id,store_id,movement_id,position_id,position_version,
                        delta_on_hand,delta_reserved,delta_quarantined,delta_other_blocked,initialization_after,trust_after)
                    VALUES (?,?,?,?,1,?,0,0,0,'INITIALIZED','UNVERIFIED')
                    """,lineBatch,lineBatch.size(),(statement,line)->{
                var position=line.position();
                statement.setObject(1,org);statement.setObject(2,store);statement.setObject(3,movement);
                statement.setObject(4,position.id());statement.setLong(5,line.quantity());
            });
            if(hasFailedBatch(linesInserted)) throw new InventoryWriteConflict();
            int[][] projectionsUpdated=jdbcTemplate.batchUpdate("""
                    UPDATE stockrescue.stock_position SET on_hand=?,reserved=0,quarantined=0,other_blocked=0,
                        initialization_state='INITIALIZED',trust_state='UNVERIFIED',version=1
                    WHERE org_id=? AND store_id=? AND id=? AND version=0 AND initialization_state='NOT_INITIALIZED'
                    """,lineBatch,lineBatch.size(),(statement,line)->{
                statement.setLong(1,line.quantity());statement.setObject(2,org);statement.setObject(3,store);
                var position=line.position();
                statement.setObject(4,position.id());
            });
            if(hasFailedBatch(projectionsUpdated)) throw new InventoryWriteConflict();
            var after=new java.util.ArrayList<StockPosition>(lineBatch.size());
            for(var line:lineBatch) {
                var before=line.position();long quantity=line.quantity();
                after.add(new StockPosition(before.id(),org,store,before.locationId(),before.productId(),before.lotId(),
                        Initialization.INITIALIZED,Trust.UNVERIFIED,new StockBuckets(quantity,0,0,0),1));
            }
            var events=new java.util.ArrayList<InventoryOutboxRow>(after.size());
            for(int index=0;index<after.size();index++) {
                var position=after.get(index);long quantity=lineBatch.get(index).quantity();UUID eventId=UUID.randomUUID();
                var envelope=new LinkedHashMap<String,Object>(Map.of("eventId",eventId,"schemaVersion",1,
                        "eventType","InventoryStockChanged","organizationId",org,"storeId",store,
                        "positionId",position.id(),"aggregateVersion",position.version(),"movementId",movement,
                        "occurredAt",recordedAt,"change",Map.of("unit","EA","delta",
                                new StockBuckets.Delta(quantity,0,0,0),"position",position)));
                envelope.put("correlationId",correlationId);
                events.add(new InventoryOutboxRow(eventId,position.id(),position.version(),json.writeValueAsString(envelope)));
            }
            int[][] outboxInserted=jdbcTemplate.batchUpdate("""
                    INSERT INTO stockrescue.inventory_outbox_event(id,org_id,store_id,movement_id,position_id,aggregate_version,
                        event_type,schema_version,payload,correlation_id)
                    VALUES (?,?,?, ?,?,?, 'InventoryStockChanged',1,CAST(? AS jsonb),?)
                    """,events,events.size(),(statement,event)->{
                statement.setObject(1,event.id());statement.setObject(2,org);statement.setObject(3,store);
                statement.setObject(4,movement);statement.setObject(5,event.positionId());statement.setLong(6,event.version());
                statement.setString(7,event.payload());statement.setString(8,correlationId);
            });
            if(hasFailedBatch(outboxInserted)) throw new InventoryWriteConflict();
            int[][] deliveriesInserted=jdbcTemplate.batchUpdate("""
                    INSERT INTO stockrescue.inventory_outbox_delivery(event_id,org_id,store_id) VALUES (?,?,?)
                    """,events,events.size(),(statement,event)->{
                statement.setObject(1,event.id());statement.setObject(2,org);statement.setObject(3,store);
            });
            if(hasFailedBatch(deliveriesInserted)) throw new InventoryWriteConflict();
        }
    }

    private record OpeningMovementLine(StockPosition position,long quantity) { }
    private record InventoryOutboxRow(UUID id,UUID positionId,long version,String payload) { }

    private static boolean hasFailedBatch(int[][] results) {
        for(int[] batch:results) for(int result:batch)
            if(result==0 || result==java.sql.Statement.EXECUTE_FAILED) return true;
        return false;
    }

    public Optional<CommandReceipt> command(UUID org, UUID actor, InventoryOperation operation, UUID requestId) {
        return jdbc.sql("""
                SELECT * FROM stockrescue.inventory_command_receipt
                WHERE org_id=:org AND actor_user_id=:actor AND operation=:operation AND request_id=:request
                """).param("org",org).param("actor",actor).param("operation",operation.name()).param("request",requestId)
                .query((row,index)->new CommandReceipt(row.getObject("id",UUID.class),org,row.getObject("store_id",UUID.class),
                        actor,row.getObject("membership_id",UUID.class),operation,requestId,row.getBytes("payload_digest"),row.getString("outcome")))
                .optional();
    }

    public boolean recordCommand(CommandReceipt receipt) {
        requireWriteTransaction();
        return jdbc.sql("""
                INSERT INTO stockrescue.inventory_command_receipt
                    (id,org_id,store_id,actor_user_id,membership_id,operation,request_id,payload_digest,outcome)
                VALUES (:id,:org,:store,:actor,:member,:operation,:request,:digest,CAST(:outcome AS jsonb))
                ON CONFLICT (org_id,actor_user_id,operation,request_id) DO NOTHING
                """).param("id",receipt.id()).param("org",receipt.organizationId()).param("store",receipt.storeId())
                .param("actor",receipt.actorId()).param("member",receipt.membershipId()).param("operation",receipt.operation().name())
                .param("request",receipt.requestId()).param("digest",receipt.payloadDigest()).param("outcome",receipt.outcome()).update()==1;
    }

    public void recordMovement(UUID id, CommandReceipt command, String reason, String evidenceReference) {
        requireWriteTransaction();
        jdbc.sql("""
                INSERT INTO stockrescue.stock_movement(id,org_id,store_id,command_id,operation,reason,evidence_reference)
                VALUES (:id,:org,:store,:command,:operation,:reason,:evidence)
                """).param("id",id).param("org",command.organizationId()).param("store",command.storeId())
                .param("command",command.id()).param("operation",command.operation().name()).param("reason",reason)
                .param("evidence",evidenceReference).update();
    }

    /** Posts signed evidence, its CAS projection and pending event in the caller's transaction. */
    public StockPosition postLine(UUID org, UUID store, UUID movement, UUID positionId, long expectedVersion,
            StockBuckets.Delta delta, Trust trust) {
        requireWriteTransaction();
        var before=position(org,store,positionId,true).orElseThrow(InventoryWriteConflict::new);
        if (before.version()!=expectedVersion) throw new InventoryWriteConflict();
        var next=before.buckets().apply(delta);
        long version=Math.incrementExact(before.version());
        jdbc.sql("""
                INSERT INTO stockrescue.stock_movement_line(org_id,store_id,movement_id,position_id,position_version,
                    delta_on_hand,delta_reserved,delta_quarantined,delta_other_blocked,initialization_after,trust_after)
                VALUES (:org,:store,:movement,:position,:version,:onHand,:reserved,:quarantined,:blocked,'INITIALIZED',:trust)
                """).param("org",org).param("store",store).param("movement",movement).param("position",positionId)
                .param("version",version).param("onHand",delta.onHand()).param("reserved",delta.reserved())
                .param("quarantined",delta.quarantined()).param("blocked",delta.otherBlocked()).param("trust",trust.name()).update();
        int changed=jdbc.sql("""
                UPDATE stockrescue.stock_position SET on_hand=:onHand,reserved=:reserved,quarantined=:quarantined,
                    other_blocked=:blocked,initialization_state='INITIALIZED',trust_state=:trust,version=:version
                WHERE org_id=:org AND store_id=:store AND id=:id AND version=:expected
                """).param("onHand",next.onHand()).param("reserved",next.reserved()).param("quarantined",next.quarantined())
                .param("blocked",next.otherBlocked()).param("trust",trust.name()).param("version",version)
                .param("org",org).param("store",store).param("id",positionId).param("expected",expectedVersion).update();
        if (changed!=1) throw new InventoryWriteConflict();
        var after=new StockPosition(positionId,org,store,before.locationId(),before.productId(),before.lotId(),
                Initialization.INITIALIZED,trust,next,version);
        recordEvent(movement,after,delta);
        return after;
    }

    /** Rebuilds only the derived position projection from immutable evidence under a repair record. */
    public StockPosition rebuildProjection(UUID org,UUID store,UUID movement,UUID runId,UUID repairId,
            UUID actor,UUID membership,UUID positionId,long expectedVersion,StockBuckets rebuilt,String reason,String evidence) {
        requireWriteTransaction();
        var before=position(org,store,positionId,true).orElseThrow(InventoryWriteConflict::new);
        if(before.version()!=expectedVersion || before.trust()!=Trust.FROZEN) throw new InventoryWriteConflict();
        long version=Math.incrementExact(before.version());
        jdbc.sql("""
                INSERT INTO stockrescue.inventory_projection_repair(id,org_id,store_id,run_id,position_id,actor_user_id,membership_id,
                    prior_version,repaired_version,on_hand,reserved,quarantined,other_blocked,trust_state,reason,evidence_reference)
                VALUES (:id,:org,:store,:run,:position,:actor,:member,:prior,:version,:onHand,:reserved,:quarantined,:blocked,'CLEAN',:reason,:evidence)
                """).param("id",repairId).param("org",org).param("store",store).param("run",runId).param("position",positionId)
                .param("actor",actor).param("member",membership).param("prior",expectedVersion).param("version",version)
                .param("onHand",rebuilt.onHand()).param("reserved",rebuilt.reserved()).param("quarantined",rebuilt.quarantined())
                .param("blocked",rebuilt.otherBlocked()).param("reason",reason).param("evidence",evidence).update();
        jdbc.sql("""
                INSERT INTO stockrescue.stock_movement_line(org_id,store_id,movement_id,position_id,position_version,
                    delta_on_hand,delta_reserved,delta_quarantined,delta_other_blocked,initialization_after,trust_after)
                VALUES (:org,:store,:movement,:position,:version,0,0,0,0,'INITIALIZED','CLEAN')
                """).param("org",org).param("store",store).param("movement",movement).param("position",positionId).param("version",version).update();
        int changed=jdbc.sql("""
                UPDATE stockrescue.stock_position SET on_hand=:onHand,reserved=:reserved,quarantined=:quarantined,
                    other_blocked=:blocked,initialization_state='INITIALIZED',trust_state='CLEAN',version=:version
                WHERE org_id=:org AND store_id=:store AND id=:id AND version=:expected AND trust_state='FROZEN'
                """).param("onHand",rebuilt.onHand()).param("reserved",rebuilt.reserved()).param("quarantined",rebuilt.quarantined())
                .param("blocked",rebuilt.otherBlocked()).param("version",version).param("org",org).param("store",store)
                .param("id",positionId).param("expected",expectedVersion).update();
        if(changed!=1) throw new InventoryWriteConflict();
        var after=new StockPosition(before.id(),org,store,before.locationId(),before.productId(),before.lotId(),Initialization.INITIALIZED,
                Trust.CLEAN,rebuilt,version);
        recordEvent(movement,after,new StockBuckets.Delta(0,0,0,0));
        return after;
    }

    private void recordEvent(UUID movement, StockPosition position, StockBuckets.Delta delta) {
        var event=UUID.randomUUID();
        String correlationId=CorrelationIds.requireValidOrNull(MDC.get("correlationId"));
        var recordedAt=jdbc.sql("SELECT recorded_at FROM stockrescue.stock_movement WHERE org_id=:org AND store_id=:store AND id=:id")
                .param("org",position.organizationId()).param("store",position.storeId()).param("id",movement)
                .query((row,index)->row.getTimestamp(1).toInstant()).single();
        var envelope=new LinkedHashMap<String,Object>(Map.of("eventId",event,"schemaVersion",1,"eventType","InventoryStockChanged",
                "organizationId",position.organizationId(),"storeId",position.storeId(),"positionId",position.id(),
                "aggregateVersion",position.version(),"movementId",movement,"occurredAt",recordedAt,
                "change",Map.of("unit","EA","delta",delta,"position",position)));
        envelope.put("correlationId",correlationId);
        var payload=json.writeValueAsString(envelope);
        jdbc.sql("""
                INSERT INTO stockrescue.inventory_outbox_event(id,org_id,store_id,movement_id,position_id,aggregate_version,
                    event_type,schema_version,payload,correlation_id)
                VALUES (:id,:org,:store,:movement,:position,:version,'InventoryStockChanged',1,CAST(:payload AS jsonb),:correlation)
                """).param("id",event).param("org",position.organizationId()).param("store",position.storeId())
                .param("movement",movement).param("position",position.id()).param("version",position.version()).param("payload",payload)
                .param("correlation",correlationId,java.sql.Types.VARCHAR).update();
        jdbc.sql("INSERT INTO stockrescue.inventory_outbox_delivery(event_id,org_id,store_id) VALUES (:id,:org,:store)")
                .param("id",event).param("org",position.organizationId()).param("store",position.storeId()).update();
    }

    private StockPosition position(ResultSet row) throws SQLException {
        return new StockPosition(row.getObject("id",UUID.class),row.getObject("org_id",UUID.class),row.getObject("store_id",UUID.class),
                row.getObject("location_id",UUID.class),row.getObject("product_id",UUID.class),row.getObject("lot_id",UUID.class),
                Initialization.valueOf(row.getString("initialization_state")),Trust.valueOf(row.getString("trust_state")),
                new StockBuckets(row.getLong("on_hand"),row.getLong("reserved"),row.getLong("quarantined"),row.getLong("other_blocked")),row.getLong("version"));
    }

    private static void requireWriteTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive() || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalStateException("Inventory writes and locks require the command transaction");
        }
    }
}
