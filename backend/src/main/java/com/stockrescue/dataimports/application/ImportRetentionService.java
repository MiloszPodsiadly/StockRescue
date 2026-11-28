package com.stockrescue.dataimports.application;

import com.stockrescue.dataimports.persistence.ImportRetentionRepository;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ImportRetentionService {
    private final ImportRetentionRepository retention;

    public ImportRetentionService(ImportRetentionRepository retention) { this.retention = retention; }

    @Scheduled(fixedDelayString = "${stockrescue.data-import.retention.fixed-delay:24h}")
    @Transactional
    public void purgeExpired() {
        retention.purgeExpiredFiles();
        retention.purgeExpiredStaging();
    }
}
