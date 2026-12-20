package com.example.ledger.ledger;

import java.util.List;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface LedgerEntryRepository extends JpaRepository<LedgerEntry, Long> {

    Page<LedgerEntry> findByAccountIdOrderByIdDesc(long accountId, Pageable pageable);

    List<LedgerEntry> findByAccountIdOrderByIdAsc(long accountId, Pageable pageable);

    List<LedgerEntry> findByTransactionIdOrderById(long transactionId);

    long countByAccountId(long accountId);
}
