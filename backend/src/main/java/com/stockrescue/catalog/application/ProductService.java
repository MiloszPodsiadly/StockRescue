package com.stockrescue.catalog.application;

import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import com.stockrescue.access.application.AccessPolicy;
import com.stockrescue.access.application.EffectivePermissions;
import com.stockrescue.access.application.EffectivePermissions.OrganizationAction;
import com.stockrescue.access.application.OrganizationUnavailableException;
import com.stockrescue.catalog.domain.CatalogFailure;
import com.stockrescue.catalog.domain.Gtin;
import com.stockrescue.catalog.persistence.ProductRepository;
import com.stockrescue.catalog.persistence.ProductRepository.Operation;
import com.stockrescue.platform.audit.AuditWriter;
import com.stockrescue.stores.application.TransferCustodyArchiveGuard;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProductService {
    public enum State { ACTIVE, ARCHIVED, ALL }
    public record View(Product product, List<OrganizationAction> allowedActions) { }
    public record Creation(View view, boolean created) { }
    public record ImportIdentityScope(String sku,String gtin) { }
    public record Page(List<View> items, boolean hasMore, boolean canCreate) { }
    public record GtinMatch(UUID productId,String sku,String name,String gtin,boolean active) { }
    public record GtinReview(String gtin,List<GtinMatch> matches,int offset,int limit,boolean hasMore,String matchSetRevision) { }
    private final AccessPolicy access;
    private final ProductRepository products;
    private final AuditWriter audit;
    private final TransferCustodyArchiveGuard transferArchiveGuard;
    public ProductService(AccessPolicy access, ProductRepository products, AuditWriter audit,
            TransferCustodyArchiveGuard transferArchiveGuard) {
        this.access=access; this.products=products; this.audit=audit; this.transferArchiveGuard=transferArchiveGuard;
    }

    @Transactional
    public Creation create(UUID actor, UUID org, UUID request, ProductData data,Boolean gtinReviewAcknowledged,String gtinReviewRevision) {
        access.requireOrganizationAction(actor,org,OrganizationAction.MANAGE_CATALOG,true);
        if (request == null || data == null) invalid();
        if (data.gtin()==null && (Boolean.TRUE.equals(gtinReviewAcknowledged) || gtinReviewRevision!=null)) invalid();
        var gtin=data.gtin()==null?null:data.gtin().value();
        var scopeVersion=gtin==null?null:products.lockGtinReviewScope(org,gtin);
        var digest=CatalogCommandDigest.of("stockrescue-product-create-v2",HexFormat.of().formatHex(data.fingerprint()),
                Boolean.toString(Boolean.TRUE.equals(gtinReviewAcknowledged)),gtinReviewRevision);
        var recorded=products.receiptIfPresent(actor,org,Operation.CREATE,request);
        if (recorded.isPresent()) {
            var previous=recorded.orElseThrow();samePayload(previous,digest);
            return new Creation(view(actor,org,existing(org,previous.productId(),false)),false);
        }
        if (gtin!=null) {
            var hasMatches=products.hasGtinMatch(org,gtin);
            if (hasMatches) {
                var currentRevision=gtinReviewRevision(org,gtin,scopeVersion);
                if (!Boolean.TRUE.equals(gtinReviewAcknowledged) || gtinReviewRevision==null
                        || !MessageDigest.isEqual(gtinReviewRevision.getBytes(StandardCharsets.US_ASCII),currentRevision.getBytes(StandardCharsets.US_ASCII)))
                    throw new CatalogFailure(CatalogFailure.Kind.GTIN_REVIEW_REQUIRED);
            } else if (Boolean.TRUE.equals(gtinReviewAcknowledged) || gtinReviewRevision!=null) {
                throw new CatalogFailure(CatalogFailure.Kind.GTIN_REVIEW_REQUIRED);
            }
        }
        var id = UUID.randomUUID();
        if (!products.reserve(actor,org,Operation.CREATE,request,id,0,digest)) {
            var previous = products.receipt(actor,org,Operation.CREATE,request);
            samePayload(previous,digest);
            return new Creation(view(actor,org,existing(org,previous.productId(),false)),false);
        }
        var created = products.create(org,id,data).orElseThrow(ProductService::conflict);
        audit.securityChange(actor,org,"product",id,"PRODUCT_CREATED",Map.of("outcome","SUCCEEDED","after",created),"Product catalog registration");
        return new Creation(view(actor,org,created),true);
    }

    /** Import port: lock the complete identity scope before resolving or changing products. */
    @Transactional
    public void lockImportIdentityScopes(UUID actor,UUID org,List<ImportIdentityScope> scopes) {
        access.requireOrganizationAction(actor,org,OrganizationAction.MANAGE_CATALOG,true);
        if(scopes==null || scopes.isEmpty() || scopes.stream().anyMatch(scope -> scope==null || scope.sku()==null)) invalid();
        var gtins=new TreeSet<String>();
        scopes.stream().map(ImportIdentityScope::gtin).filter(java.util.Objects::nonNull).forEach(gtins::add);
        gtins.forEach(gtin -> products.lockGtinReviewScope(org,gtin));
        var skus=new TreeSet<String>();
        scopes.stream().map(ImportIdentityScope::sku).forEach(skus::add);
        skus.forEach(sku -> products.lockImportSku(org,sku));
    }

    /** Import port: reuse only the exact active product identity reviewed by the preview. */
    @Transactional
    public Creation createForImport(UUID actor, UUID org, UUID request, ProductData data,
            String plannedAction,UUID plannedProductId,Long plannedProductVersion) {
        access.requireOrganizationAction(actor, org, OrganizationAction.MANAGE_CATALOG, true);
        if (request == null || data == null) invalid();
        if (!List.of("CREATE","REUSE").contains(plannedAction)
                || "CREATE".equals(plannedAction) && (plannedProductId!=null || plannedProductVersion!=null)
                || "REUSE".equals(plannedAction) && (plannedProductId==null || plannedProductVersion==null
                        || plannedProductVersion<0)) conflict();
        lockImportIdentityScopes(actor,org,List.of(new ImportIdentityScope(data.sku().value(),
                data.gtin()==null?null:data.gtin().value())));
        var existing = products.findBySkuForUpdate(org, data.sku().value());
        if (existing.isPresent()) {
            var product = existing.orElseThrow();
            if (!"REUSE".equals(plannedAction) || !product.id().equals(plannedProductId)
                    || product.version()!=plannedProductVersion || !product.active() || !product.data().equals(data)) conflict();
            if (data.gtin() != null) {
                var matches=products.gtinMatches(org,data.gtin().value(),0,2);
                if(matches.size()!=1 || !matches.getFirst().productId().equals(product.id()))
                    throw new CatalogFailure(CatalogFailure.Kind.GTIN_REVIEW_REQUIRED);
            }
            return new Creation(view(actor, org, product), false);
        }
        if (!"CREATE".equals(plannedAction)) conflict();
        return create(actor, org, request, data, Boolean.FALSE, null);
    }

    @Transactional
    public GtinReview reviewGtin(UUID actor,UUID org,String rawGtin,int offset,int limit) {
        access.requireOrganizationAction(actor,org,OrganizationAction.READ_CATALOG,false);
        if (rawGtin==null || offset<0 || offset>10000 || limit<1 || limit>100) invalid();
        var gtin=new Gtin(rawGtin).value();
        if (!products.hasGtinMatch(org,gtin)) return new GtinReview(gtin,List.of(),offset,limit,false,null);

        // Existing products were backfilled into the scope table. The shared row lock keeps the complete-set revision and page coherent with creates/archives.
        var version=products.shareGtinReviewScope(org,gtin).orElseGet(() -> products.lockGtinReviewScope(org,gtin));
        if (!products.hasGtinMatch(org,gtin)) return new GtinReview(gtin,List.of(),offset,limit,false,null);
        var matches=products.gtinMatches(org,gtin,offset,limit+1);
        var hasMore=matches.size()>limit;
        var page=matches.stream().limit(limit)
                .map(match -> new GtinMatch(match.productId(),match.sku(),match.name(),match.gtin(),match.active())).toList();
        return new GtinReview(gtin,page,offset,limit,hasMore,gtinReviewRevision(org,gtin,version));
    }

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public View detail(UUID actor, UUID org, UUID id) {
        access.requireOrganizationAction(actor,org,OrganizationAction.READ_CATALOG,false);
        return view(actor,org,existing(org,id,false));
    }

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Page list(UUID actor, UUID org, State state, String q, int offset, int limit) {
        access.requireOrganizationAction(actor,org,OrganizationAction.READ_CATALOG,false);
        if (state == null || q == null || q.length()>100 || q.codePoints().anyMatch(Character::isISOControl)
                || offset<0 || offset>10000 || limit<1 || limit>100) invalid();
        var permissions=access.permissions(actor,org);
        var rows=products.list(org,state.name(),q.strip(),offset,limit+1);
        return new Page(rows.stream().limit(limit).map(product -> view(permissions,product)).toList(),rows.size()>limit,
                permissions.organizationActions().contains(OrganizationAction.MANAGE_CATALOG));
    }

    @Transactional
    public View archive(UUID actor, UUID org, UUID id, UUID request, long expectedVersion, String reason) {
        access.requireOrganizationAction(actor,org,OrganizationAction.MANAGE_CATALOG,true);
        if (request == null || expectedVersion<0 || expectedVersion==Long.MAX_VALUE || reason == null || reason.isBlank()
                || reason.length()>500 || reason.codePoints().anyMatch(Character::isISOControl)) invalid();
        reason=reason.strip();
        var digest=CatalogCommandDigest.of(id.toString(),Long.toString(expectedVersion),reason);
        if (!products.reserve(actor,org,Operation.ARCHIVE,request,id,expectedVersion+1,digest)) {
            var previous=products.receipt(actor,org,Operation.ARCHIVE,request);
            samePayload(previous,digest);
            return view(actor,org,existing(org,previous.productId(),false));
        }
        var current=existing(org,id,false);
        if (current.data().gtin()!=null) products.lockGtinReviewScope(org,current.data().gtin().value());
        var before=existing(org,id,true);
        if (!before.active()) throw new CatalogFailure(CatalogFailure.Kind.INACTIVE);
        if (before.version()!=expectedVersion) throw conflict();
        if (transferArchiveGuard.hasOpenTransferForProduct(org, id)) throw conflict();
        var after=products.archive(org,id,expectedVersion).orElseThrow(ProductService::conflict);
        audit.securityChange(actor,org,"product",id,"PRODUCT_ARCHIVED",Map.of("outcome","SUCCEEDED","before",before,"after",after),reason);
        return view(actor,org,after);
    }

    private Product existing(UUID org, UUID id, boolean lock) { return products.detail(org,id,lock).orElseThrow(OrganizationUnavailableException::new); }
    private String gtinReviewRevision(UUID org,String gtin,long scopeVersion) {
        return HexFormat.of().formatHex(CatalogCommandDigest.of("stockrescue-gtin-match-set-v1",org.toString(),gtin,Long.toString(scopeVersion)));
    }
    private View view(UUID actor, UUID org, Product product) { return view(access.permissions(actor,org),product); }
    private View view(EffectivePermissions permissions, Product product) {
        return new View(product,product.active() && permissions.organizationActions().contains(OrganizationAction.MANAGE_CATALOG)
                ? List.of(OrganizationAction.READ_CATALOG,OrganizationAction.MANAGE_CATALOG) : List.of(OrganizationAction.READ_CATALOG));
    }
    private void samePayload(ProductRepository.Receipt receipt, byte[] digest) { if (!MessageDigest.isEqual(receipt.digest(),digest)) throw conflict(); }
    private static CatalogFailure conflict() { return new CatalogFailure(CatalogFailure.Kind.CONFLICT); }
    private static void invalid() { throw new CatalogFailure(CatalogFailure.Kind.INVALID_PRODUCT); }
}
