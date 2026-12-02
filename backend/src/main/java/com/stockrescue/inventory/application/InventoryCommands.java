package com.stockrescue.inventory.application;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import com.stockrescue.inventory.domain.StockBuckets;

public final class InventoryCommands {
    private InventoryCommands() {}
    public record PositionReference(UUID locationId,UUID productId,UUID lotId) {}
    public record ReceiveGoods(UUID requestId,PositionReference position,long quantity,String supplierKey,String documentType,
            String documentReference,String documentLineReference,Instant physicallyReceivedAt,String reason,String evidenceReference,
            Long expectedVersion) {
        public ReceiveGoods(UUID requestId,PositionReference position,long quantity,String supplierKey,String documentType,
                String documentReference,String documentLineReference,Instant physicallyReceivedAt,String reason,String evidenceReference) {
            this(requestId,position,quantity,supplierKey,documentType,documentReference,documentLineReference,physicallyReceivedAt,reason,evidenceReference,null);
        }
    }
    public record ReceiveGoodsDocument(UUID requestId,String supplierKey,String documentType,String documentReference,
            Instant physicallyReceivedAt,String reason,String evidenceReference,List<ReceiveGoodsDocumentLine> lines) { }
    public record ReceiveGoodsDocumentLine(String documentLineReference,PositionReference position,long quantity,Long expectedVersion) { }
    public record ReceiptDocumentLineResult(String documentLineReference,long quantity,UUID positionId,long version,StockBuckets buckets,
            long available,UUID allocationId) { }
    public record ReceiptDocumentResult(UUID receiptId,UUID movementId,List<ReceiptDocumentLineResult> lines) {
        public ReceiptDocumentResult { lines=List.copyOf(lines); }
    }
    public record ReceiptDocumentSubmission(ReceiptDocumentResult result,boolean created) { }
    /** A null expectedVersion requests an atomic quantity operation against the current locked state. */
    public record StockChange(UUID requestId,UUID positionId,Long expectedVersion,long quantity,String reason,String evidenceReference) {}
    public record AllocationChange(StockChange stock,UUID allocationId) {}
    public record Result(UUID movementId,UUID positionId,long positionVersion,StockBuckets buckets,UUID allocationId,UUID receiptId) {}
    public record OpeningBalance(UUID requestId,UUID importRunId,UUID manifestId,UUID approvalId,byte[] previewDigest,
            byte[] scopeDigest,java.time.Instant cutoverAt,String storeTimezone,String sourceDocumentType,
            String sourceDocumentReference,List<OpeningBalanceLine> lines) {
        public OpeningBalance {
            previewDigest=previewDigest==null?null:previewDigest.clone();
            scopeDigest=scopeDigest==null?null:scopeDigest.clone();
            lines=lines==null?null:List.copyOf(lines);
        }
        @Override public byte[] previewDigest() { return previewDigest==null?null:previewDigest.clone(); }
        @Override public byte[] scopeDigest() { return scopeDigest==null?null:scopeDigest.clone(); }
    }
    public record OpeningBalanceLine(UUID fileId,int scanGeneration,int recordNumber,UUID locationId,UUID productId,
            UUID lotId,long quantity,String sourceReference,long storeVersion,long productVersion,long lotVersion,
            long locationVersion,String policyId,long policyVersion,String classificationConfirmationId,
            long classificationProductVersion) { }
    public record OpeningBalancePosition(UUID positionId,UUID locationId,UUID productId,UUID lotId,
            long quantity,long version,StockBuckets buckets) { }
    public record OpeningBalanceResult(UUID commandId,UUID movementId,UUID importRunId,UUID reconciliationRunId,
            long totalUnits,int countLineCount,List<OpeningBalancePosition> positions) {
        public OpeningBalanceResult { positions=List.copyOf(positions); }
    }
}
