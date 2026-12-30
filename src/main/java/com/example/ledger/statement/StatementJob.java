package com.example.ledger.statement;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "statement_jobs")
public class StatementJob {

    @Id
    private UUID id;

    @Column(name = "account_id", nullable = false)
    private long accountId;

    @Column(name = "requested_by", nullable = false)
    private long requestedBy;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private JobStatus status;

    @Column(columnDefinition = "LONGTEXT")
    private String content;

    @Column(columnDefinition = "TEXT")
    private String error;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    protected StatementJob() {
    }

    public StatementJob(long accountId, long requestedBy) {
        this.id = UUID.randomUUID();
        this.accountId = accountId;
        this.requestedBy = requestedBy;
        this.status = JobStatus.PENDING;
        this.createdAt = Instant.now();
    }

    public UUID getId() {
        return id;
    }

    public long getAccountId() {
        return accountId;
    }

    public long getRequestedBy() {
        return requestedBy;
    }

    public JobStatus getStatus() {
        return status;
    }

    public String getContent() {
        return content;
    }

    public String getError() {
        return error;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }

    public void markRunning() {
        this.status = JobStatus.RUNNING;
    }

    public void markDone(String csv) {
        this.status = JobStatus.DONE;
        this.content = csv;
        this.completedAt = Instant.now();
    }

    public void markFailed(String message) {
        this.status = JobStatus.FAILED;
        this.error = message;
        this.completedAt = Instant.now();
    }
}
