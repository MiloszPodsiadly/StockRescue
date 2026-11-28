package com.stockrescue.dataimports.persistence;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ImportRetentionRepository {
    private final JdbcClient jdbc;

    public ImportRetentionRepository(JdbcClient jdbc) { this.jdbc = jdbc; }

    public void purgeExpiredFiles() {
        jdbc.sql("""
                WITH expired AS (
                    SELECT f.org_id,f.run_id,f.id FROM stockrescue.data_import_file f
                    JOIN stockrescue.data_import_run r ON r.org_id=f.org_id AND r.id=f.run_id
                    WHERE f.content IS NOT NULL AND f.uploaded_at<=clock_timestamp()-INTERVAL '90 days'
                      AND (r.status IN ('RECONCILED','REJECTED','FAILED_TERMINAL','ABORTED')
                        OR (r.status='COMMITTED' AND r.dataset_type<>'OPENING_STOCK'))
                    ORDER BY f.uploaded_at,f.id LIMIT 100 FOR UPDATE OF f SKIP LOCKED
                )
                UPDATE stockrescue.data_import_file f SET content=NULL,purged_at=clock_timestamp()
                FROM expired e WHERE f.org_id=e.org_id AND f.run_id=e.run_id AND f.id=e.id
                """).update();
    }

    public void purgeExpiredStaging() {
        jdbc.sql("""
                WITH expired AS (
                    SELECT s.org_id,s.run_id,s.file_id,s.scan_generation,s.record_number
                    FROM stockrescue.data_import_staging_row s
                    JOIN stockrescue.data_import_run r ON r.org_id=s.org_id AND r.id=s.run_id
                    WHERE s.raw_values IS NOT NULL AND s.staged_at<=clock_timestamp()-INTERVAL '365 days'
                      AND (r.status IN ('RECONCILED','REJECTED','FAILED_TERMINAL','ABORTED')
                        OR (r.status='COMMITTED' AND r.dataset_type<>'OPENING_STOCK'))
                    ORDER BY s.staged_at,s.run_id,s.record_number LIMIT 500 FOR UPDATE OF s SKIP LOCKED
                )
                UPDATE stockrescue.data_import_staging_row s SET raw_values=NULL,purged_at=clock_timestamp()
                FROM expired e WHERE s.org_id=e.org_id AND s.run_id=e.run_id AND s.file_id=e.file_id
                  AND s.scan_generation=e.scan_generation AND s.record_number=e.record_number
                """).update();
    }
}
