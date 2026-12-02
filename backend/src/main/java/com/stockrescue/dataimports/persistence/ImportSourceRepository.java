package com.stockrescue.dataimports.persistence;

import java.sql.Types;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.stockrescue.dataimports.domain.DataImportSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ImportSourceRepository {
    private final JdbcClient jdbc;

    public ImportSourceRepository(JdbcClient jdbc) { this.jdbc = jdbc; }

    public void lockKey(UUID organizationId, UUID storeId, String sourceKey) {
        String key = organizationId + ":" + (storeId == null ? "organization" : storeId) + ":" + sourceKey;
        jdbc.sql("SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtextextended(:key,0))) AS locked")
                .param("key", key).query(Long.class).single();
    }

    public Optional<DataImportSource> find(UUID organizationId, UUID sourceId) {
        return jdbc.sql("""
                SELECT id,org_id,store_id,source_key,source_kind,display_name
                FROM stockrescue.data_import_source WHERE org_id=:org AND id=:id
                """)
                .param("org", organizationId).param("id", sourceId)
                .query((row, index) -> new DataImportSource(row.getObject("id", UUID.class), row.getObject("org_id", UUID.class),
                        row.getObject("store_id", UUID.class), row.getString("source_key"),
                        DataImportSource.Kind.valueOf(row.getString("source_kind")), row.getString("display_name")))
                .optional();
    }

    public Optional<DataImportSource> byKey(UUID organizationId, UUID storeId, String sourceKey) {
        return jdbc.sql("""
                SELECT id,org_id,store_id,source_key,source_kind,display_name
                FROM stockrescue.data_import_source WHERE org_id=:org AND store_id IS NOT DISTINCT FROM :store AND source_key=:key
                """)
                .param("org", organizationId).param("store", storeId, Types.OTHER).param("key", sourceKey)
                .query((row, index) -> new DataImportSource(row.getObject("id", UUID.class), row.getObject("org_id", UUID.class),
                        row.getObject("store_id", UUID.class), row.getString("source_key"),
                        DataImportSource.Kind.valueOf(row.getString("source_kind")), row.getString("display_name")))
                .optional();
    }

    public List<DataImportSource> list(UUID organizationId, UUID membershipId, boolean organizationAdmin, int offset, int limit) {
        return jdbc.sql("""
                SELECT s.id,s.org_id,s.store_id,s.source_key,s.source_kind,s.display_name
                FROM stockrescue.data_import_source s
                WHERE s.org_id=:org AND (s.store_id IS NULL OR EXISTS (
                    SELECT 1 FROM stockrescue.store st WHERE st.org_id=s.org_id AND st.id=s.store_id AND st.active
                      AND (:admin OR EXISTS (SELECT 1 FROM stockrescue.store_grant g WHERE g.org_id=s.org_id
                          AND g.membership_id=:membership AND g.store_id=st.id AND g.state='ACTIVE'))
                ))
                ORDER BY s.store_id NULLS FIRST,s.source_key COLLATE "C",s.id LIMIT :limit OFFSET :offset
                """)
                .param("org", organizationId).param("membership", membershipId).param("admin", organizationAdmin)
                .param("limit", limit).param("offset", offset)
                .query((row, index) -> new DataImportSource(row.getObject("id", UUID.class), row.getObject("org_id", UUID.class),
                        row.getObject("store_id", UUID.class), row.getString("source_key"),
                        DataImportSource.Kind.valueOf(row.getString("source_kind")), row.getString("display_name")))
                .list();
    }

    public void create(DataImportSource source, UUID actor, UUID membership, UUID auditEntry) {
        jdbc.sql("""
                INSERT INTO stockrescue.data_import_source(id,org_id,store_id,source_key,source_kind,display_name,
                    audit_entry_id,created_by_membership_id,created_by_user_id)
                VALUES (:id,:org,:store,:key,:kind,:name,:audit,:membership,:actor)
                """)
                .param("id", source.id()).param("org", source.organizationId()).param("store", source.storeId(), Types.OTHER)
                .param("key", source.key()).param("kind", source.kind().name()).param("name", source.displayName())
                .param("audit", auditEntry).param("membership", membership).param("actor", actor).update();
    }
}
