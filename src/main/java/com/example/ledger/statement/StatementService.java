package com.example.ledger.statement;

import java.util.UUID;

import com.example.ledger.account.AccountService;
import com.example.ledger.auth.AuthUser;
import com.example.ledger.auth.Role;
import com.example.ledger.common.ApiException;

import org.springframework.stereotype.Service;

@Service
public class StatementService {

    private final AccountService accounts;
    private final StatementJobRepository jobs;
    private final StatementWorker worker;

    public StatementService(AccountService accounts, StatementJobRepository jobs, StatementWorker worker) {
        this.accounts = accounts;
        this.jobs = jobs;
        this.worker = worker;
    }

    /**
     * Not @Transactional on purpose: the job row must be committed BEFORE the async worker looks it up,
     * otherwise the worker could run first and not find it.
     */
    public StatementJobResponse request(AuthUser user, long accountId) {
        accounts.loadAccessible(user, accountId); // ownership check
        StatementJob job = jobs.save(new StatementJob(accountId, user.userId()));
        worker.generate(job.getId());
        return StatementJobResponse.from(job);
    }

    public StatementJobResponse get(AuthUser user, UUID jobId) {
        StatementJob job = jobs.findById(jobId)
                .orElseThrow(() -> ApiException.notFound("JOB_NOT_FOUND", "Statement job not found"));
        if (job.getRequestedBy() != user.userId() && user.role() != Role.ADMIN) {
            throw ApiException.forbidden("NOT_JOB_OWNER", "You do not have access to this statement");
        }
        return StatementJobResponse.from(job);
    }
}
