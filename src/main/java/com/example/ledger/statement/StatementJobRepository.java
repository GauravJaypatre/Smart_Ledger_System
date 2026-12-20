package com.example.ledger.statement;

import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface StatementJobRepository extends JpaRepository<StatementJob, UUID> {
}
