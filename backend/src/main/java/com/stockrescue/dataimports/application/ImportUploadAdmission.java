package com.stockrescue.dataimports.application;

import java.util.concurrent.Semaphore;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public final class ImportUploadAdmission {
    private final Semaphore permits;

    public ImportUploadAdmission(@Value("${stockrescue.data-import.upload.max-concurrent:2}") int configuredLimit) {
        permits = new Semaphore(Math.max(1, Math.min(2, configuredLimit)), true);
    }

    public boolean tryAcquire() { return permits.tryAcquire(); }
    public void release() { permits.release(); }
}
