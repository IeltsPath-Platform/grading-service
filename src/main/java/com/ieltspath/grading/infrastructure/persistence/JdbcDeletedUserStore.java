package com.ieltspath.grading.infrastructure.persistence;

import com.ieltspath.grading.application.shared.port.DeletedUserStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Repository
public class JdbcDeletedUserStore implements DeletedUserStore {
    private final JdbcTemplate jdbc;

    public JdbcDeletedUserStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean isDeleted(UUID userId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM deleted_users WHERE user_id = ?)",
                Boolean.class, userId));
    }

    @Override
    public void recordDeletion(UUID eventId, UUID userId, Instant occurredAt) {
        Timestamp at = Timestamp.from(occurredAt);
        jdbc.update("INSERT INTO deleted_users(user_id, deleted_at) VALUES (?, ?) ON CONFLICT (user_id) DO NOTHING",
                userId, at);
        jdbc.update("""
                INSERT INTO user_deletion_jobs(event_id, user_id, status, created_at) VALUES (?, ?, 'PENDING', ?)
                ON CONFLICT (event_id) DO NOTHING
                """, eventId, userId, at);
    }

    public record Job(UUID eventId, UUID userId, int attempts) { }

    public List<Job> claimPendingJobs(int limit, long leaseSeconds, int maxAttempts) {
        // A job that crashed on its last attempt would stay PROCESSING for ever; once its lease is over it is FAILED.
        jdbc.update("""
                UPDATE user_deletion_jobs
                SET status = 'FAILED', completed_at = CURRENT_TIMESTAMP, last_error = COALESCE(last_error, 'LEASE_EXPIRED')
                WHERE status = 'PROCESSING' AND attempts >= ?
                  AND claimed_at < CURRENT_TIMESTAMP - make_interval(secs => ?)
                """, maxAttempts, leaseSeconds);
        return jdbc.query("""
                UPDATE user_deletion_jobs
                SET status = 'PROCESSING', claimed_at = CURRENT_TIMESTAMP, attempts = attempts + 1
                WHERE event_id IN (
                    SELECT event_id FROM user_deletion_jobs
                    WHERE (status = 'PENDING'
                           OR (status = 'PROCESSING' AND claimed_at < CURRENT_TIMESTAMP - make_interval(secs => ?)))
                      AND attempts < ?
                    ORDER BY created_at
                    LIMIT ? FOR UPDATE SKIP LOCKED)
                RETURNING event_id, user_id, attempts
                """, (rs, row) -> new Job(rs.getObject("event_id", UUID.class), rs.getObject("user_id", UUID.class),
                rs.getInt("attempts")), leaseSeconds, maxAttempts, limit);
    }

    /** Removes the learner's essays, spoken answers, grades and counts; a result still waiting for the broker goes too. */
    public void eraseLearner(UUID userId) {
        jdbc.update("DELETE FROM outbox_events WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM writing_gradings WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM speaking_gradings WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM daily_usage WHERE user_id = ?", userId);
    }

    public void markJobDone(UUID eventId) {
        jdbc.update("""
                UPDATE user_deletion_jobs SET status = 'DONE', completed_at = CURRENT_TIMESTAMP, last_error = NULL
                WHERE event_id = ?
                """, eventId);
    }

    public void markJobFailed(UUID eventId, String errorCode) {
        jdbc.update("""
                UPDATE user_deletion_jobs SET status = 'FAILED', last_error = ?, completed_at = CURRENT_TIMESTAMP
                WHERE event_id = ?
                """, errorCode, eventId);
    }

    public void recordJobError(UUID eventId, String errorCode) {
        jdbc.update("UPDATE user_deletion_jobs SET last_error = ? WHERE event_id = ?", errorCode, eventId);
    }
}
