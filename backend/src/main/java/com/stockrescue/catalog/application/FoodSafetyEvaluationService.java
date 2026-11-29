package com.stockrescue.catalog.application;

import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import com.stockrescue.access.application.AccessPolicy;
import com.stockrescue.access.application.EffectivePermissions.OrganizationAction;
import com.stockrescue.access.application.EffectivePermissions.StoreAction;
import com.stockrescue.access.application.OrganizationUnavailableException;
import com.stockrescue.catalog.application.FoodSafetyEvaluation.Operation;
import com.stockrescue.catalog.persistence.FoodSafetyPolicyRepository;
import com.stockrescue.catalog.persistence.FoodSafetyProductClassificationConfirmationRepository;
import com.stockrescue.catalog.persistence.LotRepository;
import com.stockrescue.catalog.persistence.ProductRepository;
import com.stockrescue.stores.application.OperationalConfiguration.Zone;
import com.stockrescue.stores.application.StorageLocation;
import com.stockrescue.stores.application.Store;
import com.stockrescue.stores.persistence.StoreRepository;
import com.stockrescue.stores.persistence.ZoneRepository;
import com.stockrescue.stores.persistence.StorageLocationRepository;
import com.stockrescue.catalog.domain.CatalogFailure;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class FoodSafetyEvaluationService {
    public static final class OpeningSession {
        private final UUID actor;
        private final UUID organization;
        private final Store store;
        private final Map<UUID, ManufacturerLot> lots = new HashMap<>();
        private final Map<UUID, Product> products = new HashMap<>();
        private final Map<UUID, StorageLocation> locations = new HashMap<>();
        private final Map<UUID, Zone> zones = new HashMap<>();
        private final Map<PolicyKey, Optional<FoodSafetyPolicyVersion>> policies = new HashMap<>();
        private final Map<UUID, Optional<FoodSafetyProductClassificationConfirmation>> confirmations = new HashMap<>();

        private OpeningSession(UUID actor, UUID organization, Store store) {
            this.actor = actor;
            this.organization = organization;
            this.store = store;
        }
    }

    private record PolicyKey(com.stockrescue.catalog.domain.ProductCategory category,
            com.stockrescue.stores.application.OperationalConfiguration.TemperatureClass temperature) { }

    private final AccessPolicy access; private final LotRepository lots; private final ProductRepository products;
    private final StoreRepository stores; private final ZoneRepository zones; private final FoodSafetyPolicyRepository policies; private final Clock clock;
    private final FoodSafetyProductClassificationConfirmationRepository classificationConfirmations;
    private final StorageLocationRepository locations;
    private final FoodSafetyEvaluator evaluator=new FoodSafetyEvaluator();
    public FoodSafetyEvaluationService(AccessPolicy access,LotRepository lots,ProductRepository products,StoreRepository stores,ZoneRepository zones,
            StorageLocationRepository locations,FoodSafetyPolicyRepository policies,
            FoodSafetyProductClassificationConfirmationRepository classificationConfirmations,Clock clock) {
        this.access=access;this.lots=lots;this.products=products;this.stores=stores;this.zones=zones;this.locations=locations;
        this.policies=policies;this.classificationConfirmations=classificationConfirmations;this.clock=clock;
    }
    /** Serializes opening against policy revisions while the caller holds the canonical product context lock. */
    @Transactional
    public void lockOpeningPolicyScope(UUID org,UUID productId) {
        var product=products.detail(org,productId,false).orElseThrow(OrganizationUnavailableException::new);
        policies.lockScope(org,product.data().category(),product.data().temperatureClass());
    }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public FoodSafetyEvaluation evaluate(UUID actor,UUID org,UUID lotId,UUID storeId,UUID zoneId,UUID locationId,Operation operation) {
        access.requireOrganizationAction(actor,org,OrganizationAction.READ_CATALOG,false);
        access.requireStoreIncludingArchived(actor,org,storeId,StoreAction.READ_STORE,false);
        if (zoneId!=null && locationId!=null) throw new CatalogFailure(CatalogFailure.Kind.INVALID_STORAGE_CONTEXT);
        var lot=lots.detail(org,lotId).orElseThrow(OrganizationUnavailableException::new);
        var product=products.detail(org,lot.data().productId(),false).orElseThrow(OrganizationUnavailableException::new);
        var store=stores.detail(org,storeId).orElseThrow(OrganizationUnavailableException::new);
        var location=locationId==null?null:locations.detail(org,storeId,locationId,false).orElseThrow(OrganizationUnavailableException::new);
        var actualZone=location==null?zoneId:location.data().zoneId();
        var zone=actualZone==null?null:zones.detail(org,storeId,actualZone,false).orElseThrow(OrganizationUnavailableException::new);
        var policy=policies.current(org,product.data().category(),product.data().temperatureClass()).orElse(null);
        var evaluatedAt=clock.instant();
        var operatorConfirmation=classificationConfirmations.latest(org,product.id()).orElse(null);
        return evaluator.evaluate(new FoodSafetyEvaluator.Context(lot,product,store,zone,policy,location),operation,evaluatedAt,
                operatorConfirmation);
    }

    /** Reuses locked, versioned parent evidence while evaluating every position in one complete opening count. */
    public OpeningSession openingSession(UUID actor, UUID org, UUID storeId) {
        access.requireOrganizationAction(actor, org, OrganizationAction.READ_CATALOG, false);
        access.requireStoreIncludingArchived(actor, org, storeId, StoreAction.READ_STORE, false);
        var store = stores.detail(org, storeId).orElseThrow(() -> new OrganizationUnavailableException());
        return new OpeningSession(actor, org, store);
    }

    public FoodSafetyEvaluation evaluateOpening(OpeningSession session, UUID lotId, UUID locationId, Operation operation) {
        var lot = session.lots.computeIfAbsent(lotId,
                id -> lots.detail(session.organization, id).orElseThrow(() -> new OrganizationUnavailableException()));
        var product = session.products.computeIfAbsent(lot.data().productId(),
                id -> products.detail(session.organization, id, false).orElseThrow(() -> new OrganizationUnavailableException()));
        var location = session.locations.computeIfAbsent(locationId,
                id -> locations.detail(session.organization, session.store.id(), id, false)
                        .orElseThrow(() -> new OrganizationUnavailableException()));
        var zoneId = location.data().zoneId();
        var zone = session.zones.computeIfAbsent(zoneId,
                id -> zones.detail(session.organization, session.store.id(), id, false)
                        .orElseThrow(() -> new OrganizationUnavailableException()));
        var policyKey = new PolicyKey(product.data().category(), product.data().temperatureClass());
        var policy = session.policies.computeIfAbsent(policyKey,
                key -> policies.current(session.organization, key.category(), key.temperature())).orElse(null);
        var confirmation = session.confirmations.computeIfAbsent(product.id(),
                id -> classificationConfirmations.latest(session.organization, id));
        return evaluator.evaluate(new FoodSafetyEvaluator.Context(lot, product, session.store, zone, policy, location),
                operation, clock.instant(), confirmation.orElse(null));
    }
}
