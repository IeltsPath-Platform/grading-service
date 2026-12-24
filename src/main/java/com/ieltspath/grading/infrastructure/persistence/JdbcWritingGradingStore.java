package com.ieltspath.grading.infrastructure.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ieltspath.events.grading.WritingGradingCompletedV1;
import com.ieltspath.events.grading.WritingGradingRequestedV1;
import com.ieltspath.grading.application.writing.port.WritingGradingStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

@Repository
public class JdbcWritingGradingStore implements WritingGradingStore {
    private static final String CLAIMED = """
             RETURNING g.payload::text AS payload, g.attempts, g.quota_day, g.correlation_id
            """;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final RowMapper<Claim> claims;

    public JdbcWritingGradingStore(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
        this.claims = (rs, row) -> new Claim(read(rs.getString("payload")), rs.getInt("attempts"),
                rs.getObject("quota_day", LocalDate.class), rs.getString("correlation_id"));
    }

    @Override
    @Transactional
    public boolean accept(WritingGradingRequestedV1 request, String correlationId, String traceContext) {
        var data = request.data();
        return jdbc.update("""
                INSERT INTO writing_gradings(request_id, requester, subject_id, group_id, user_id, payload, status,
                                             correlation_id, trace_context)
                VALUES (?, ?, ?, ?, ?, CAST(? AS JSONB), 'PENDING', ?, ?)
                ON CONFLICT (request_id) DO NOTHING
                """, request.eventId(), data.requester(), data.subjectId(), data.groupId(), data.userId(), write(request),
                correlationId, traceContext) == 1;
    }

    @Override
    @Transactional
    public boolean publishResultAgain(UUID requestId) {
        // A new outbox row with the original payload: the consumer sees the same event id and applies it once.
        return jdbc.update("""
                INSERT INTO outbox_events(id, event_type, requester, user_id, payload, created_at, correlation_id,
                                          trace_context)
                SELECT ?, ?, requester, user_id, result, CURRENT_TIMESTAMP, correlation_id, trace_context
                FROM writing_gradings WHERE request_id = ? AND result IS NOT NULL
                """, UUID.randomUUID(), WritingGradingCompletedV1.EVENT_TYPE, requestId) == 1;
    }

    @Override
    @Transactional
    public List<Claim> claimDue(int limit, int maxAttempts, Instant now, Instant staleBefore) {
        return jdbc.query("""
                UPDATE writing_gradings g SET status = 'PROCESSING', attempts = g.attempts + 1, claimed_at = ?
                FROM (SELECT request_id FROM writing_gradings
                      WHERE attempts < ? AND ((status = 'PENDING' AND next_attempt_at <= ?)
                                              OR (status = 'PROCESSING' AND claimed_at < ?))
                      ORDER BY next_attempt_at, created_at
                      LIMIT ? FOR UPDATE SKIP LOCKED) due
                WHERE g.request_id = due.request_id
                """ + CLAIMED, claims, Timestamp.from(now), maxAttempts, Timestamp.from(now),
                Timestamp.from(staleBefore), limit);
    }

    @Override
    @Transactional
    public List<Claim> claimAbandoned(int limit, int maxAttempts, Instant now, Instant staleBefore) {
        // The claim counts as one more attempt, so an answer that still arrives for the lost claim is refused.
        return jdbc.query("""
                UPDATE writing_gradings g SET attempts = g.attempts + 1, claimed_at = ?
                FROM (SELECT request_id FROM writing_gradings
                      WHERE status = 'PROCESSING' AND attempts >= ? AND claimed_at < ?
                      ORDER BY claimed_at
                      LIMIT ? FOR UPDATE SKIP LOCKED) lost
                WHERE g.request_id = lost.request_id
                """ + CLAIMED, claims, Timestamp.from(now), maxAttempts, Timestamp.from(staleBefore), limit);
    }

    @Override
    @Transactional
    public boolean useDailyAllowance(Claim claim, LocalDate day, int limit) {
        // The unit and its day are written together, so a crash after this point never loses or doubles it.
        int marked = jdbc.update("""
                UPDATE writing_gradings SET quota_day = ?
                WHERE request_id = ? AND status = 'PROCESSING' AND attempts = ? AND quota_day IS NULL
                """, day, claim.requestId(), claim.attempt());
        if (marked == 0) return true;
        UUID userId = claim.request().data().userId();
        int used = jdbc.update("""
                INSERT INTO daily_usage(user_id, usage_day, used) VALUES (?, ?, 1)
                ON CONFLICT (user_id, usage_day) DO UPDATE SET used = daily_usage.used + 1
                WHERE daily_usage.used < ?
                """, userId, day, limit);
        if (used == 1) return true;
        jdbc.update("UPDATE writing_gradings SET quota_day = NULL WHERE request_id = ?", claim.requestId());
        return false;
    }

    @Override
    @Transactional
    public void retryAt(Claim claim, String failureCode, Instant nextAttempt) {
        jdbc.update("""
                UPDATE writing_gradings SET status = 'PENDING', failure_code = ?, claimed_at = NULL, next_attempt_at = ?
                WHERE request_id = ? AND status = 'PROCESSING' AND attempts = ?
                """, failureCode, Timestamp.from(nextAttempt), claim.requestId(), claim.attempt());
    }

    @Override
    @Transactional
    public boolean finish(Claim claim, WritingGradingCompletedV1 result) {
        var data = result.data();
        boolean graded = WritingGradingCompletedV1.GRADED.equals(data.status());
        if (!graded) {
            // Read in the same transaction as the update below: a lost claim matches no row in either statement.
            jdbc.update("""
                    UPDATE daily_usage u SET used = u.used - 1 FROM writing_gradings g
                    WHERE g.request_id = ? AND g.status = 'PROCESSING' AND g.attempts = ? AND g.quota_day = u.usage_day
                      AND g.user_id = u.user_id AND u.used > 0
                    """, claim.requestId(), claim.attempt());
        }
        int finished = jdbc.update("""
                UPDATE writing_gradings SET status = ?, failure_code = ?, result = CAST(? AS JSONB), completed_at = ?,
                    claimed_at = NULL, quota_day = CASE WHEN ? THEN quota_day END
                WHERE request_id = ? AND status = 'PROCESSING' AND attempts = ?
                """, data.status(), data.failureCode(), write(result), Timestamp.from(result.occurredAt()), graded,
                claim.requestId(), claim.attempt());
        if (finished == 0) return false;
        return publishResultAgain(claim.requestId());
    }

    @Override
    @Transactional
    public int deleteFinishedBefore(Instant cutoff, int limit) {
        return jdbc.update("""
                DELETE FROM writing_gradings WHERE request_id IN (
                    SELECT request_id FROM writing_gradings WHERE completed_at < ?
                    ORDER BY completed_at LIMIT ? FOR UPDATE SKIP LOCKED)
                """, Timestamp.from(cutoff), limit);
    }

    private WritingGradingRequestedV1 read(String payload) {
        try {
            return json.readValue(payload, WritingGradingRequestedV1.class);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("A stored grading request cannot be read");
        }
    }

    /** The cause is left out of the exception: its message can quote the essay. */
    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("A grading event cannot be written");
        }
    }
}
