package com.ekyc.worker.audit;

/**
 * Writes one audit event into the audit schema.
 *
 * <p><strong>Why this is an interface and not a concrete class.</strong> The audit row is
 * more than the event: it carries a sequence number, a payload hash and two chain hashes
 * (decision D19). Computing those correctly — allocating the sequence number safely under
 * concurrency, reading the chain's tail under a lock, hashing the canonical payload — is
 * task 5.9's job, and it is a substantial piece of work with its own rules.
 *
 * <p>Task 5.8's job is different, and it is about the CONSUMPTION side: dedup on the event
 * id, carrying the correlation ID through, taking the actor and the tenant from the
 * envelope, and never acknowledging a message that was not written. None of that needs to
 * know how a hash is computed. So the listener talks to this port, and the implementation
 * behind it is task 5.9's {@code AuditService}.
 *
 * <p><strong>Why the transaction boundary sits here.</strong> The method takes no
 * {@code TransactionTemplate} and opens no transaction. The caller owns the transaction —
 * because the dedup insert and the audit insert must commit together (see
 * {@link com.ekyc.worker.common.ConsumerDedupService}), and a writer that opened its own
 * transaction would break that pairing: the dedup row would commit first, and a failure
 * after it would leave the event marked as processed while its audit row did not exist. The
 * retry would then be swallowed as a duplicate, and the audit row would be lost forever.
 *
 * <p>So the implementation of this port MUST write through the caller's
 * {@link org.springframework.jdbc.core.JdbcTemplate} and MUST NOT open a transaction of its
 * own.
 */
public interface AuditEventWriter {

    /**
     * Writes one audit event.
     *
     * <p><strong>Called inside the caller's transaction.</strong> The implementation must
     * join the ambient transaction rather than starting one.
     *
     * @param event the event to write
     */
    void append(AuditEvent event);
}
