package com.example.ledger.recon;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** ADMIN only (enforced in SecurityConfig for /api/v1/admin/**). */
@RestController
@RequestMapping("/api/v1/admin")
public class AdminController {

    private final ReconciliationService reconciliation;

    public AdminController(ReconciliationService reconciliation) {
        this.reconciliation = reconciliation;
    }

    @GetMapping("/reconciliation")
    public ReconciliationResult latest() {
        ReconciliationResult last = reconciliation.lastResult();
        return last != null ? last : reconciliation.run();
    }

    @PostMapping("/reconciliation/run")
    public ReconciliationResult runNow() {
        return reconciliation.run();
    }
}
