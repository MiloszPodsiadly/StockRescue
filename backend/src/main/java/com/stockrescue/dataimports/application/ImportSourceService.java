package com.stockrescue.dataimports.application;

import java.util.Map;
import java.util.UUID;

import com.stockrescue.access.application.AccessPolicy;
import com.stockrescue.access.application.EffectivePermissions.OrganizationAction;
import com.stockrescue.access.application.EffectivePermissions.StoreAction;
import com.stockrescue.access.application.OrganizationAccess.OrganizationRole;
import com.stockrescue.access.application.OrganizationUnavailableException;
import com.stockrescue.dataimports.domain.DataImportSource;
import com.stockrescue.dataimports.persistence.ImportSourceRepository;
import com.stockrescue.platform.audit.AuditWriter;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ImportSourceService {
    private final AccessPolicy access;
    private final ImportSourceRepository sources;
    private final AuditWriter audit;

    public ImportSourceService(AccessPolicy access, ImportSourceRepository sources, AuditWriter audit) {
        this.access = access;
        this.sources = sources;
        this.audit = audit;
    }

    @Transactional
    public DataImportSource register(UUID actor, UUID organizationId, String sourceKey, DataImportSource.Kind kind,
            String displayName, UUID storeId) {
        var member = access.requireOrganizationAction(actor, organizationId, OrganizationAction.MANAGE_DATA_IMPORTS, true);
        validate(sourceKey, kind, displayName);
        if (storeId != null) access.requireStore(actor, organizationId, storeId, StoreAction.READ_STORE, false);
        sources.lockKey(organizationId, storeId, sourceKey);
        var existing = sources.byKey(organizationId, storeId, sourceKey);
        if (existing.isPresent()) {
            var saved = existing.orElseThrow();
            if (saved.kind() != kind || !saved.displayName().equals(displayName)) {
                throw new ImportFailure(ImportFailure.Kind.SOURCE_IDENTITY_CONFLICT);
            }
            return saved;
        }
        UUID id = UUID.randomUUID();
        var source = new DataImportSource(id, organizationId, storeId, sourceKey, kind, displayName);
        UUID auditId = audit.securityChangeWithId(actor, organizationId, "data-import-source", id, "IMPORT_SOURCE_REGISTERED",
                Map.of("sourceKey", sourceKey, "sourceKind", kind.name(), "storeId", storeId == null ? "organization" : storeId),
                "Register data source");
        sources.create(source, actor, member.membershipId(), auditId);
        return source;
    }

    @Transactional(readOnly = true)
    public SourcePage list(UUID actor, UUID organizationId, int offset, int limit) {
        if (offset < 0 || offset > 10000 || limit < 1 || limit > 100) throw new ImportFailure(ImportFailure.Kind.INVALID_INPUT);
        var permissions = access.permissions(actor, organizationId);
        boolean admin = permissions.organization().role() == OrganizationRole.ORG_ADMIN;
        var rows = sources.list(organizationId, permissions.organization().membershipId(), admin, offset, limit + 1);
        return new SourcePage(rows.stream().limit(limit).toList(), rows.size() > limit);
    }

    private static void validate(String key, DataImportSource.Kind kind, String name) {
        if (key == null || key.isBlank() || !key.equals(key.strip()) || codePoints(key) > 128
                || key.codePoints().anyMatch(Character::isISOControl)
                || kind == null || name == null || name.isBlank() || !name.equals(name.strip()) || codePoints(name) > 160
                || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new ImportFailure(ImportFailure.Kind.INVALID_INPUT);
        }
    }

    private static int codePoints(String value) { return value.codePointCount(0, value.length()); }

    public record SourcePage(java.util.List<DataImportSource> items, boolean hasMore) { }
}
