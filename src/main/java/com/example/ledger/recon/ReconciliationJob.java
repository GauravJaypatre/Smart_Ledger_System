package com.example.ledger.recon;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Scheduled trigger. Kept in its own bean so the call to ReconciliationService.run() goes through
 * the Spring proxy and therefore gets its transaction settings.
 * Limitation: with several app instances every instance would run it; a lock such as ShedLock would fix that.
 */
@Component
public class ReconciliationJob {

    private final ReconciliationService service;
    private final boolean enabled;

    public ReconciliationJob(ReconciliationService service,
                             @Value("${app.reconciliation.enabled:true}") boolean enabled) {
        this.service = service;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelayString = "${app.reconciliation.interval-ms:300000}",
            initialDelayString = "${app.reconciliation.initial-delay-ms:60000}")
    public void scheduledRun() {
        if (enabled) {
            service.run();
        }
    }
}
