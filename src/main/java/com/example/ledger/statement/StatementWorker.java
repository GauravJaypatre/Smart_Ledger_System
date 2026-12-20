package com.example.ledger.statement;

import java.util.List;
import java.util.UUID;

import com.example.ledger.ledger.LedgerEntry;
import com.example.ledger.ledger.LedgerEntryRepository;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

/** Builds the CSV on a bounded background pool so the HTTP request returns immediately (202). */
@Component
public class StatementWorker {

    private static final Logger log = LoggerFactory.getLogger(StatementWorker.class);
    private static final int MAX_ROWS = 10_000;

    private final StatementJobRepository jobs;
    private final LedgerEntryRepository entries;

    public StatementWorker(StatementJobRepository jobs, LedgerEntryRepository entries) {
        this.jobs = jobs;
        this.entries = entries;
    }

    @Async("statementExecutor")
    public void generate(UUID jobId) {
        StatementJob job = jobs.findById(jobId).orElse(null);
        if (job == null) {
            log.warn("Statement job {} not found", jobId);
            return;
        }
        try {
            job.markRunning();
            jobs.save(job);

            List<LedgerEntry> rows = entries.findByAccountIdOrderByIdAsc(job.getAccountId(), PageRequest.of(0, MAX_ROWS));
            StringBuilder csv = new StringBuilder("entry_id,transaction_id,direction,amount_minor,balance_after_minor,created_at\n");
            for (LedgerEntry e : rows) {
                csv.append(e.getId()).append(',')
                        .append(e.getTransactionId()).append(',')
                        .append(e.getDirection()).append(',')
                        .append(e.getAmount()).append(',')
                        .append(e.getBalanceAfter()).append(',')
                        .append(e.getCreatedAt()).append('\n');
            }
            job.markDone(csv.toString());
            jobs.save(job);
        } catch (RuntimeException e) {
            log.error("Statement job {} failed", jobId, e);
            job.markFailed(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            jobs.save(job);
        }
    }
}
