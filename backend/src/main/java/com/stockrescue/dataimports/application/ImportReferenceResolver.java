package com.stockrescue.dataimports.application;

import java.time.LocalDate;
import java.time.Clock;
import java.time.Instant;
import java.time.Year;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.stockrescue.access.application.OrganizationUnavailableException;
import com.stockrescue.catalog.application.LotService;
import com.stockrescue.catalog.application.ManufacturerLot;
import com.stockrescue.catalog.application.Product;
import com.stockrescue.catalog.application.ProductService;
import com.stockrescue.catalog.application.ProductService.State;
import com.stockrescue.catalog.application.FoodSafetyProductClassificationConfirmationService;
import com.stockrescue.catalog.application.FoodSafetyPolicyService;
import com.stockrescue.catalog.application.FoodSafetyPolicyVersion;
import com.stockrescue.catalog.domain.DateMarking;
import com.stockrescue.catalog.domain.LotIdentityState;
import com.stockrescue.dataimports.domain.ImportDataset;
import com.stockrescue.saleshistory.domain.ObservationKind;
import com.stockrescue.saleshistory.domain.HistoricalBusinessDatePolicy;
import com.stockrescue.saleshistory.domain.SalesHistoryObservation;
import com.stockrescue.saleshistory.persistence.SalesHistoryRepository;
import com.stockrescue.stores.application.StorageLocation;
import com.stockrescue.stores.application.StorageLocationService;
import com.stockrescue.stores.application.Store;
import com.stockrescue.stores.application.StoreService;
import com.stockrescue.stores.domain.StoreData;

/** Resolves mapped references through the owning modules' authorized application contracts. */
final class ImportReferenceResolver {
    private static final int PAGE_SIZE = 100;
    private final ProductService products;
    private final LotService lots;
    private final StoreService stores;
    private final StorageLocationService locations;
    private final FoodSafetyProductClassificationConfirmationService classifications;
    private final FoodSafetyPolicyService policies;
    private final SalesHistoryRepository salesHistory;
    private final UUID actor;
    private final UUID organization;
    private final UUID sourceId;
    private final UUID scopedStoreId;
    private final Instant evaluationTime;
    private final Map<String, Lookup<Product>> productCache = new HashMap<>();
    private final Map<String, Lookup<Store>> storeCache = new HashMap<>();
    private final Map<LotLookupKey, List<ManufacturerLot>> lotCache = new HashMap<>();
    private final Map<String, Lookup<StorageLocation>> locationCache = new HashMap<>();
    private final Map<UUID, FoodSafetyProductClassificationConfirmationService.ConfirmationResult> classificationCache = new HashMap<>();
    private final Map<String, Optional<FoodSafetyPolicyVersion>> policyCache = new HashMap<>();

    ImportReferenceResolver(ProductService products, LotService lots, StoreService stores,
            StorageLocationService locations, FoodSafetyProductClassificationConfirmationService classifications,
            FoodSafetyPolicyService policies, SalesHistoryRepository salesHistory, UUID actor, UUID organization,
            UUID sourceId, UUID scopedStoreId, Clock clock) {
        this.products = products; this.lots = lots; this.stores = stores; this.locations = locations;
        this.classifications = classifications;
        this.policies = policies;
        this.salesHistory = salesHistory;
        this.actor = actor; this.organization = organization; this.sourceId = sourceId; this.scopedStoreId = scopedStoreId;
        this.evaluationTime = clock.instant();
    }

    Resolution resolve(ImportDataset dataset, Map<String, String> row) {
        var issues = new java.util.ArrayList<ImportRowCanonicalizer.Issue>();
        var evidence = new HashMap<String, Object>();
        String action = switch (dataset) {
            case STORES, PRODUCTS, LOTS -> "CREATE";
            case OPENING_STOCK -> "OPENING_BALANCE";
            case DAILY_SALES, AVAILABILITY -> "OBSERVE";
        };

        if (dataset == ImportDataset.STORES) {
            var existing = findStore(row.get("code"));
            if (existing.limited()) issues.add(error("code", "STORE_LOOKUP_LIMIT", "The store identity search exceeded its safe result limit."));
            else if (existing.value().isPresent()) {
                var store = existing.value().orElseThrow();
                if (!store.active()) {
                    issues.add(error("code", "STORE_ARCHIVED", "An archived store with this code cannot be reused."));
                } else if (sameStore(store.data(), row)) {
                    action = "REUSE";
                    evidence.put("storeId", store.id().toString()); evidence.put("storeVersion", store.version());
                } else issues.add(error("code", "STORE_IDENTITY_CONFLICT", "A store with this code exists with different business details."));
            }
        }

        if (dataset == ImportDataset.PRODUCTS) {
            var existing = findProduct(row.get("sku"));
            Product exactSkuProduct = null;
            if (existing.limited()) issues.add(error("sku", "PRODUCT_LOOKUP_LIMIT", "The product identity search exceeded its safe result limit."));
            else if (existing.value().isPresent()) {
                var product = existing.value().orElseThrow();
                if (!product.active()) {
                    issues.add(error("sku", "PRODUCT_ARCHIVED", "An archived product with this SKU cannot be reused."));
                } else if (sameProduct(product, row)) {
                    action = "REUSE";
                    exactSkuProduct = product;
                } else {
                    issues.add(error("sku", "PRODUCT_IDENTITY_CONFLICT", "A product with this SKU exists with different catalog details."));
                }
                evidence.put("productId", product.id().toString()); evidence.put("productVersion", product.version());
            }
            String gtin = row.get("gtin");
            if (gtin != null) {
                var review = products.reviewGtin(actor, organization, gtin, 0, 100);
                boolean exactOwnMatch = exactSkuProduct != null && !review.hasMore() && review.matches().size() == 1
                        && review.matches().getFirst().productId().equals(exactSkuProduct.id());
                if (!review.matches().isEmpty() && !exactOwnMatch
                        || exactSkuProduct != null && exactSkuProduct.data().gtin() != null && review.matches().isEmpty()) {
                    issues.add(error("gtin", "GTIN_REVIEW_REQUIRED", "This GTIN has existing catalog matches that require operator review."));
                }
            }
            issues.add(warning("classification_profile", "PRODUCT_OPERATOR_CONFIRMATION_REQUIRED",
                    "The mapped evidence is not an operator confirmation; complete the existing classification workflow before using this product."));
        }

        if (dataset == ImportDataset.LOTS || dataset == ImportDataset.OPENING_STOCK
                || dataset == ImportDataset.DAILY_SALES || dataset == ImportDataset.AVAILABILITY) {
            var store = resolveStore(row.get("store"), issues);
            if (store != null) {
                evidence.put("storeId", store.id().toString()); evidence.put("storeVersion", store.version());
                evidence.put("storeTimezone", store.data().zoneId());
                if (!store.active()) issues.add(error("store", "STORE_ARCHIVED", "The referenced store is archived."));
            }
            var product = resolveProduct(row.get("sku"), issues);
            if (product != null) {
                evidence.put("productId", product.id().toString()); evidence.put("productVersion", product.version());
                evidence.put("productCategory", product.data().category().name());
                evidence.put("productTemperatureClass", product.data().temperatureClass().name());
                if (!product.active()) issues.add(error("sku", "PRODUCT_ARCHIVED", "The referenced product is archived."));
                if (dataset == ImportDataset.LOTS || dataset == ImportDataset.OPENING_STOCK) {
                    var confirmation = classification(product.id());
                    evidence.put("classificationStatus", confirmation.status().name());
                    if (confirmation.confirmation() != null) {
                        evidence.put("classificationConfirmationId", confirmation.confirmation().id().toString());
                        evidence.put("classificationProductVersion", confirmation.confirmation().productVersion());
                    }
                    if (confirmation.status() != com.stockrescue.catalog.application.FoodSafetyProductClassificationConfirmation.Status.CURRENT_OPERATOR_CONFIRMED) {
                        issues.add(error("sku", "PRODUCT_CLASSIFICATION_EVIDENCE_REQUIRED", "Current operator classification evidence is required."));
                    }
                    var policy = policy(product);
                    if (policy.isEmpty()) {
                        if (dataset == ImportDataset.OPENING_STOCK) {
                            issues.add(error("sku", "FOOD_SAFETY_POLICY_REQUIRED", "Opening stock requires a current reviewed food-safety policy."));
                        } else {
                            issues.add(warning("sku", "FOOD_SAFETY_POLICY_REVIEW_REQUIRED", "Review the current food-safety policy before this lot can be used."));
                        }
                    } else {
                        var currentPolicy = policy.orElseThrow();
                        evidence.put("policyId", currentPolicy.id().toString());
                        evidence.put("policyVersion", currentPolicy.version());
                        evidence.put("policyReviewStatus", currentPolicy.reviewStatus().name());
                    }
                }
            }
            if (dataset == ImportDataset.LOTS && product != null) {
                evidence.put("lotCode", row.get("manufacturer_lot"));
                if (row.get("manufacturer_identity_key") != null) {
                    evidence.put("manufacturerIdentityKey", row.get("manufacturer_identity_key"));
                }
                var matches = findLot(product.id(), row.get("manufacturer_lot"), row.get("manufacturer_identity_key"));
                if (matches.size() > 1) {
                    issues.add(error("manufacturer_identity_key", "AMBIGUOUS_LOT_IDENTITY",
                            "Map the confirmed manufacturer identity key to distinguish this product and lot code."));
                } else if (!matches.isEmpty()) {
                    var lot = matches.getFirst();
                    evidence.put("lotId", lot.id().toString()); evidence.put("lotVersion", lot.version());
                    evidence.put("lotIdentityState", lot.data().identityState().name());
                    if (lot.data().manufacturerIdentityKey() != null) {
                        evidence.put("lotManufacturerIdentityKey", lot.data().manufacturerIdentityKey());
                    }
                    if (!lot.active()) issues.add(error("manufacturer_lot", "LOT_ARCHIVED", "The matching lot is archived."));
                    else if (!sameLot(lot, row, product.id())) {
                        issues.add(error("manufacturer_lot", "LOT_IDENTITY_CONFLICT", "A lot with this product identity exists with different evidence."));
                    } else action = "REUSE";
                }
            }
            if (dataset == ImportDataset.OPENING_STOCK && product != null) {
                var lot = resolveLot(product.id(), row.get("lot"), row.get("manufacturer_identity_key"), issues);
                if (lot != null) {
                    evidence.put("lotId", lot.id().toString()); evidence.put("lotVersion", lot.version());
                    evidence.put("lotIdentity", lot.data().identityState().name());
                    evidence.put("lotCode", lot.data().lotCode());
                    if (lot.data().manufacturerIdentityKey() != null) {
                        evidence.put("lotManufacturerIdentityKey", lot.data().manufacturerIdentityKey());
                    }
                    evidence.put("lotRecallStatus", lot.recallState().name()); evidence.put("lotDamageStatus", lot.damageState().name());
                    evidence.put("dateMarkingType", lot.data().dateMarking().type().name());
                    evidence.put("datePrecision", lot.data().dateMarking().precision().name());
                    if (!lot.active()) issues.add(error("lot", "LOT_ARCHIVED", "The referenced lot is archived."));
                    validateOpeningEvidence(lot, product, row, issues);
                }
                var location = resolveLocation(row.get("storage_location"), issues);
                if (location != null) {
                    evidence.put("locationId", location.id().toString()); evidence.put("locationVersion", location.version());
                    evidence.put("locationTemperatureClass", location.temperatureClass().name());
                    evidence.put("locationZoneId", location.data().zoneId().toString());
                    evidence.put("locationStoreActive", location.storeActive());
                    evidence.put("locationZoneActive", location.zoneActive());
                    if (!location.usable()) issues.add(error("storage_location", "LOCATION_UNAVAILABLE", "The referenced storage location is inactive."));
                    if (product.data().temperatureClass() != location.temperatureClass()) {
                        issues.add(error("storage_location", "STORAGE_INCOMPATIBLE", "The storage location temperature class does not match the product."));
                    }
                }
            }
            if ((dataset == ImportDataset.DAILY_SALES || dataset == ImportDataset.AVAILABILITY)
                    && store != null && product != null && store.active() && product.active()) {
                var kind = ObservationKind.valueOf(dataset.name());
                var businessDate = LocalDate.parse(row.get("local_date"));
                boolean dateClosed = HistoricalBusinessDatePolicy.isClosed(businessDate, store.data().zoneId(), evaluationTime);
                if (!dateClosed) {
                    issues.add(error("local_date", "HISTORY_DATE_NOT_CLOSED",
                            "Only completed dates before the store-local current date may be imported."));
                }
                var existing = dateClosed
                        ? salesHistory.byBusinessIdentity(organization, kind, store.id(), product.id(), businessDate, false)
                        : Optional.<SalesHistoryObservation>empty();
                if (existing.isPresent()) {
                    var observation = existing.orElseThrow();
                    evidence.put("observationId", observation.id().toString());
                    evidence.put("observationRevision", observation.revision());
                    evidence.put("observationKnownAt", observation.knownAt().toString());
                    if (!observation.sourceId().equals(sourceId)) {
                        issues.add(error("source_reference", "HISTORY_SOURCE_OVERLAP",
                                "Another source already reports this store, product and business date."));
                    } else if (observation.storeTimezone().equals(store.data().zoneId())
                            && observation.quality() == SalesHistoryObservation.Quality.SOURCE_REPORTED
                            && sameHistoryObservation(observation, kind, row)) {
                        action = "REUSE";
                    } else {
                        issues.add(error("source_reference", "HISTORY_CORRECTION_REQUIRED",
                                "This source has a different observation for the business date; use an explicit audited correction."));
                    }
                }
            }
        }
        return new Resolution(action, Map.copyOf(evidence), List.copyOf(issues));
    }

    private static boolean sameHistoryObservation(SalesHistoryObservation current, ObservationKind kind,
            Map<String, String> row) {
        if (!current.sourceReference().equals(row.get("source_reference"))) return false;
        return kind == ObservationKind.DAILY_SALES
                ? java.util.Objects.equals(current.soldQuantity(), Long.valueOf(row.get("sold_quantity")))
                        && current.inStockFlag() == null
                : java.util.Objects.equals(current.inStockFlag(), Boolean.valueOf(row.get("in_stock_flag")))
                        && current.soldQuantity() == null;
    }

    private Store resolveStore(String code, List<ImportRowCanonicalizer.Issue> issues) {
        if (scopedStoreId != null) {
            var cached = storeCache.computeIfAbsent("scope", ignored -> {
                try { return new Lookup<>(Optional.of(stores.detail(actor, organization, scopedStoreId).store()), false); }
                catch (OrganizationUnavailableException unavailable) { return new Lookup<>(Optional.empty(), false); }
            });
            if (cached.value().isEmpty()) issues.add(error("store", "STORE_UNAVAILABLE", "The scoped store is unavailable to this operator."));
            else if (code != null && !cached.value().orElseThrow().data().code().equals(code)) {
                issues.add(error("store", "STORE_SCOPE_MISMATCH", "The row does not belong to the store selected for this import."));
                return null;
            }
            return cached.value().orElse(null);
        }
        var lookup = findStore(code);
        if (lookup.limited()) issues.add(error("store", "STORE_LOOKUP_LIMIT", "The store identity search exceeded its safe result limit."));
        else if (lookup.value().isEmpty()) issues.add(error("store", "STORE_NOT_FOUND", "The referenced store does not exist or is unavailable."));
        return lookup.value().orElse(null);
    }

    private Product resolveProduct(String sku, List<ImportRowCanonicalizer.Issue> issues) {
        var lookup = findProduct(sku);
        if (lookup.limited()) issues.add(error("sku", "PRODUCT_LOOKUP_LIMIT", "The product identity search exceeded its safe result limit."));
        else if (lookup.value().isEmpty()) issues.add(error("sku", "PRODUCT_NOT_FOUND", "The referenced product does not exist."));
        return lookup.value().orElse(null);
    }

    private ManufacturerLot resolveLot(UUID productId, String lotCode, String manufacturerIdentityKey,
            List<ImportRowCanonicalizer.Issue> issues) {
        var matches = findLot(productId, lotCode, manufacturerIdentityKey);
        if (matches.size() > 1) {
            issues.add(error("manufacturer_identity_key", "AMBIGUOUS_LOT_IDENTITY",
                    "Map the confirmed manufacturer identity key to distinguish this product and lot code."));
            return null;
        }
        if (matches.isEmpty()) {
            issues.add(error("lot", "LOT_NOT_FOUND", "The referenced lot does not exist for this product and identity."));
            return null;
        }
        return matches.getFirst();
    }

    private StorageLocation resolveLocation(String code, List<ImportRowCanonicalizer.Issue> issues) {
        if (scopedStoreId == null) {
            issues.add(error("storage_location", "STORE_SCOPE_REQUIRED", "Opening stock requires one explicitly selected store."));
            return null;
        }
        var lookup = locationCache.computeIfAbsent(code, key -> searchLocation(key));
        if (lookup.limited()) issues.add(error("storage_location", "LOCATION_LOOKUP_LIMIT", "The location identity search exceeded its safe result limit."));
        else if (lookup.value().isEmpty()) issues.add(error("storage_location", "LOCATION_NOT_FOUND", "The referenced storage location does not exist or is unavailable."));
        return lookup.value().orElse(null);
    }

    private Lookup<Product> findProduct(String sku) {
        return productCache.computeIfAbsent(sku, key -> {
            int offset = 0;
            do {
                var page = products.list(actor, organization, State.ALL, key, offset, PAGE_SIZE);
                var exact = page.items().stream().map(view -> view.product()).filter(product -> product.data().sku().value().equals(key)).findFirst();
                if (exact.isPresent()) return new Lookup<>(exact, false);
                offset += page.items().size();
                if (!page.hasMore()) return new Lookup<>(Optional.empty(), false);
            } while (offset <= 10000);
            return new Lookup<>(Optional.empty(), true);
        });
    }

    private Lookup<Store> findStore(String code) {
        return storeCache.computeIfAbsent("code:" + code, ignored -> {
            int offset = 0;
            do {
                var page = stores.list(actor, organization, StoreService.State.ALL, code, offset, PAGE_SIZE);
                var exact = page.items().stream().map(view -> view.store()).filter(store -> store.data().code().equals(code)).findFirst();
                if (exact.isPresent()) return new Lookup<>(exact, false);
                offset += page.items().size();
                if (!page.hasMore()) return new Lookup<>(Optional.empty(), false);
            } while (offset <= 10000);
            return new Lookup<>(Optional.empty(), true);
        });
    }

    private List<ManufacturerLot> findLot(UUID productId, String lotCode, String manufacturerIdentityKey) {
        return lotCache.computeIfAbsent(new LotLookupKey(productId, lotCode, manufacturerIdentityKey),
                ignored -> lots.importIdentityMatches(actor, organization, scopedStoreId, productId,
                        lotCode, manufacturerIdentityKey));
    }

    Optional<LotService.ImportIdentityScope> lotIdentityScope(ImportDataset dataset, Map<String, String> row) {
        if (dataset != ImportDataset.LOTS && dataset != ImportDataset.OPENING_STOCK) return Optional.empty();
        var product = findProduct(row.get("sku"));
        String lotCode = dataset == ImportDataset.LOTS ? row.get("manufacturer_lot") : row.get("lot");
        if (product.limited() || product.value().isEmpty() || lotCode == null) return Optional.empty();
        return Optional.of(new LotService.ImportIdentityScope(product.value().orElseThrow().id(), lotCode));
    }

    void lockLotIdentityScopes(List<LotService.ImportIdentityScope> scopes) {
        lots.lockImportIdentityScopes(actor, organization, scopedStoreId, scopes);
    }

    private Lookup<StorageLocation> searchLocation(String code) {
        int offset = 0;
        do {
            var page = locations.list(actor, organization, scopedStoreId, true, code, offset, PAGE_SIZE);
            var exact = page.items().stream().filter(location -> location.data().code().equals(code)).findFirst();
            if (exact.isPresent()) return new Lookup<>(exact, false);
            offset += page.items().size();
            if (!page.hasMore()) return new Lookup<>(Optional.empty(), false);
        } while (offset <= 10000);
        return new Lookup<>(Optional.empty(), true);
    }

    private FoodSafetyProductClassificationConfirmationService.ConfirmationResult classification(UUID productId) {
        return classificationCache.computeIfAbsent(productId,
                ignored -> classifications.confirmation(actor, organization, productId));
    }

    private Optional<FoodSafetyPolicyVersion> policy(Product product) {
        String key = product.data().category().name() + ':' + product.data().temperatureClass().name();
        return policyCache.computeIfAbsent(key, ignored -> Optional.ofNullable(policies.history(actor, organization,
                product.data().category(), product.data().temperatureClass(), 0, 1).current()));
    }

    private static boolean sameStore(StoreData current, Map<String, String> row) {
        return current.name().equals(row.get("name")) && current.zoneId().equals(row.get("timezone"))
                && java.util.Objects.equals(current.addressLine1(), row.get("address_line1"))
                && java.util.Objects.equals(current.city(), row.get("city"))
                && java.util.Objects.equals(current.postalCode(), row.get("postal_code"))
                && java.util.Objects.equals(current.countryCode(), row.get("country_code"));
    }

    private static boolean sameProduct(Product current, Map<String, String> row) {
        var data = current.data();
        return data.sku().value().equals(row.get("sku")) && data.name().equals(row.get("name"))
                && data.baseUnit().name().equals(row.get("base_unit"))
                && data.category().name().equals(row.get("category"))
                && data.temperatureClass().name().equals(row.get("storage_category"))
                && java.util.Objects.equals(data.gtin() == null ? null : data.gtin().value(), row.get("gtin"));
    }

    private static boolean sameLot(ManufacturerLot lot, Map<String, String> row, UUID productId) {
        var data = lot.data(); var marking = data.dateMarking();
        var manufacturer = data.manufacturerProvenance(); var dateEvidence = marking.provenance().orElse(null);
        return data.productId().equals(productId) && data.lotCode().equals(row.get("manufacturer_lot"))
                && data.identityState().name().equals(row.get("identity_state"))
                && java.util.Objects.equals(data.manufacturerIdentityKey(), row.get("manufacturer_identity_key"))
                && java.util.Objects.equals(manufacturer == null ? null : manufacturer.source(), row.get("manufacturer_source"))
                && java.util.Objects.equals(manufacturer == null ? null : manufacturer.reference(), row.get("manufacturer_reference"))
                && data.manufacturerVerified() == Boolean.parseBoolean(row.get("manufacturer_verified"))
                && marking.labeledValue().equals(row.get("date_label")) && marking.type().name().equals(row.get("date_marking_type"))
                && marking.precision().name().equals(row.get("date_precision"))
                && java.util.Objects.equals(dateEvidence == null ? null : dateEvidence.source(), row.get("date_source"))
                && java.util.Objects.equals(dateEvidence == null ? null : dateEvidence.reference(), row.get("date_reference"));
    }

    private static void validateOpeningEvidence(ManufacturerLot lot, Product product, Map<String, String> row,
            List<ImportRowCanonicalizer.Issue> issues) {
        var data = lot.data(); DateMarking date = data.dateMarking();
        if (data.identityState() != LotIdentityState.CONFIRMED || !data.manufacturerVerified()
                || data.manufacturerProvenance() == null || data.manufacturerProvenance().reference() == null) {
            issues.add(error("lot", "LOT_IDENTITY_UNVERIFIED", "Opening stock requires explicit confirmed manufacturer identity evidence."));
        }
        if (date.type() == com.stockrescue.catalog.domain.DateMarkingType.UNKNOWN
                || date.precision() == com.stockrescue.catalog.domain.DatePrecision.UNKNOWN
                || date.provenance().isEmpty() || date.provenance().orElseThrow().reference() == null) {
            issues.add(error("lot", "LOT_DATE_EVIDENCE_REQUIRED", "Opening stock requires explicit date marking and provenance evidence."));
        }
        if (lot.recallState() != ManufacturerLot.RecallState.NOT_REPORTED
                || lot.damageState() != ManufacturerLot.DamageState.NOT_REPORTED || lot.statusProvenance() == null
                || lot.statusProvenance().reference() == null) {
            issues.add(error("lot", "LOT_SAFETY_EVIDENCE_REQUIRED", "Opening stock requires current explicit recall and damage evidence."));
        }
        LocalDate asOf = LocalDate.parse(row.get("as_of_date"));
        LocalDate expiry = dateValue(date);
        if (expiry != null && expiry.isBefore(asOf)) {
            issues.add(error("lot", "LOT_DATE_INELIGIBLE", "The lot marking is before the opening stock date."));
        }
        if (product.data().category() == com.stockrescue.catalog.domain.ProductCategory.UNCLASSIFIED) {
            issues.add(error("sku", "PRODUCT_CLASSIFICATION_REQUIRED", "Opening stock requires current operator food-safety classification evidence."));
        }
    }

    private static LocalDate dateValue(DateMarking date) {
        try {
            return switch (date.precision()) {
                case DAY -> LocalDate.parse(date.labeledValue());
                case MONTH -> YearMonth.parse(date.labeledValue()).atEndOfMonth();
                case YEAR -> Year.parse(date.labeledValue()).atDay(Year.of(Year.parse(date.labeledValue()).getValue()).length());
                case UNKNOWN -> null;
            };
        } catch (RuntimeException invalid) { return null; }
    }

    private static ImportRowCanonicalizer.Issue error(String field, String code, String message) {
        return new ImportRowCanonicalizer.Issue(field, code, message, "ERROR");
    }
    private static ImportRowCanonicalizer.Issue warning(String field, String code, String message) {
        return new ImportRowCanonicalizer.Issue(field, code, message, "WARNING");
    }

    record Resolution(String planAction, Map<String, Object> evidence, List<ImportRowCanonicalizer.Issue> issues) { }
    private record Lookup<T>(Optional<T> value, boolean limited) { }
    private record LotLookupKey(UUID productId, String lotCode, String manufacturerIdentityKey) { }
}
