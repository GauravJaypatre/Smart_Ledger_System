package com.example.ledger.account;

import java.util.List;
import java.util.Optional;

import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AccountRepository extends JpaRepository<Account, Long> {

    /**
     * Locks one account with a row-level write lock (SELECT ... FOR UPDATE) by primary key.
     * Callers locking multiple accounts must invoke this individually in ascending id order so
     * InnoDB row lock acquisition order is deterministic regardless of query planner choices.
     * IMPORTANT: do not load these accounts earlier in the same transaction. A row already in the
     * persistence context would keep its old (possibly stale) balance after the lock is granted.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Account a where a.id = :id")
    Optional<Account> lockById(@Param("id") Long id);

    List<Account> findByUserIdOrderById(Long userId);

    // Scalar queries: they return values, not managed entities, so they cannot cause stale reads.
    @Query("select a.currency from Account a where a.id = :id")
    Optional<String> findCurrencyById(@Param("id") Long id);

    @Query("select a.id from Account a where a.type = :type and a.currency = :currency")
    Optional<Long> findIdByTypeAndCurrency(@Param("type") AccountType type, @Param("currency") String currency);
}
