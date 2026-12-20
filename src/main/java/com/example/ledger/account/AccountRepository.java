package com.example.ledger.account;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AccountRepository extends JpaRepository<Account, Long> {

    /**
     * Locks the given accounts with a row-level write lock, always in ascending id order.
     * A fixed lock order is what prevents deadlocks between A->B and B->A transfers.
     * IMPORTANT: do not load these accounts earlier in the same transaction. A row already in the
     * persistence context would keep its old (possibly stale) balance after the lock is granted.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Account a where a.id in :ids order by a.id")
    List<Account> lockAllByIdOrdered(@Param("ids") Collection<Long> ids);

    List<Account> findByUserIdOrderById(Long userId);

    // Scalar queries: they return values, not managed entities, so they cannot cause stale reads.
    @Query("select a.currency from Account a where a.id = :id")
    Optional<String> findCurrencyById(@Param("id") Long id);

    @Query("select a.id from Account a where a.type = :type and a.currency = :currency")
    Optional<Long> findIdByTypeAndCurrency(@Param("type") AccountType type, @Param("currency") String currency);
}
