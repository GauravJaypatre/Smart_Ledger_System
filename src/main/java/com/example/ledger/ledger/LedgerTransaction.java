package com.example.ledger.ledger;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** One business operation. Its ledger entries always sum to zero (debits = credits). */
@Entity
@Table(name = "transactions")
public class LedgerTransaction {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private TxType type;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private TxStatus status;

    @Column(nullable = false, unique = true, length = 64)
    private String reference;

    @Column(name = "created_by")
    private Long createdBy;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected LedgerTransaction() {
    }

    public LedgerTransaction(TxType type, Long createdBy) {
        this.type = type;
        this.status = TxStatus.COMPLETED;
        this.reference = UUID.randomUUID().toString();
        this.createdBy = createdBy;
        this.createdAt = Instant.now();
    }

    public Long getId() {
        return id;
    }

    public TxType getType() {
        return type;
    }

    public TxStatus getStatus() {
        return status;
    }

    public String getReference() {
        return reference;
    }

    public Long getCreatedBy() {
        return createdBy;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
