package com.example.ledger.recon;

import java.time.Instant;
import java.util.List;

public record ReconciliationResult(Instant ranAt, long accountsChecked, List<Long> mismatchedAccountIds,
                                   List<Long> unbalancedTransactionIds, long totalDebits, long totalCredits,
                                   boolean ok) {
}
