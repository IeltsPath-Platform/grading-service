package com.ieltspath.grading.infrastructure.scheduler;

import com.ieltspath.grading.infrastructure.persistence.JdbcDeletedUserStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

/** Claims pending or expired account deletions with a lease and erases what this service keeps about the learner. */
@Component
public class UserDeletionJobWorker {
    private static final Logger log = LoggerFactory.getLogger(UserDeletionJobWorker.class);

    private final JdbcDeletedUserStore store;
    private final TransactionTemplate transaction;
    private final long leaseSeconds;
    private final int maxAttempts;

    public UserDeletionJobWorker(JdbcDeletedUserStore store, PlatformTransactionManager transactionManager,
                                 @Value("${grading.user-deletion.lease-seconds:300}") long leaseSeconds,
                                 @Value("${grading.user-deletion.max-attempts:10}") int maxAttempts) {
        this.store = store;
        this.transaction = new TransactionTemplate(transactionManager);
        this.leaseSeconds = leaseSeconds;
        this.maxAttempts = maxAttempts;
    }

    @Scheduled(fixedDelayString = "${grading.user-deletion.poll-delay-ms:10000}")
    public void processPending() {
        List<JdbcDeletedUserStore.Job> claimed = transaction.execute(
                status -> store.claimPendingJobs(5, leaseSeconds, maxAttempts));
        if (claimed == null) return;
        for (var job : claimed) {
            try {
                transaction.executeWithoutResult(status -> {
                    store.eraseLearner(job.userId());
                    store.markJobDone(job.eventId());
                });
            } catch (RuntimeException failure) {
                String errorCode = failure.getClass().getSimpleName();
                boolean last = job.attempts() >= maxAttempts;
                log.warn("User deletion job failed: eventId={}, attempts={}, givenUp={}, errorCode={}", job.eventId(),
                        job.attempts(), last, errorCode);
                transaction.executeWithoutResult(status -> {
                    if (last) store.markJobFailed(job.eventId(), errorCode);
                    else store.recordJobError(job.eventId(), errorCode);
                });
            }
        }
    }
}
