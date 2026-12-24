package com.ieltspath.grading.infrastructure.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ieltspath.events.grading.SpeakingGradeCompletedV1;
import com.ieltspath.events.grading.SpeakingGradeRequestedV1;
import com.ieltspath.grading.application.speaking.port.SpeakingGradingStore;
import com.ieltspath.grading.domain.speaking.vo.SpeechAnalysis;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class JdbcSpeakingGradingStore implements SpeakingGradingStore {
    private static final String CLAIMED = """
             RETURNING g.payload::text AS payload, g.attempts, g.correlation_id
            """;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final RowMapper<Claim> claims;

    public JdbcSpeakingGradingStore(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
        this.claims = (rs, row) -> new Claim(read(rs.getString("payload"), SpeakingGradeRequestedV1.class),
                rs.getInt("attempts"), rs.getString("correlation_id"));
    }

    @Override
    @Transactional
    public boolean accept(SpeakingGradeRequestedV1 request, String correlationId, String traceContext) {
        var data = request.data();
        return jdbc.update("""
                INSERT INTO speaking_gradings(request_id, requester, subject_id, group_id, user_id, payload, status,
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
                FROM speaking_gradings WHERE request_id = ? AND result IS NOT NULL
                """, UUID.randomUUID(), SpeakingGradeCompletedV1.EVENT_TYPE, requestId) == 1;
    }

    @Override
    @Transactional
    public List<Claim> claimDue(int limit, int maxAttempts, Instant now, Instant staleBefore) {
        return jdbc.query("""
                UPDATE speaking_gradings g SET status = 'PROCESSING', attempts = g.attempts + 1, claimed_at = ?
                FROM (SELECT request_id FROM speaking_gradings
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
                UPDATE speaking_gradings g SET attempts = g.attempts + 1, claimed_at = ?
                FROM (SELECT request_id FROM speaking_gradings
                      WHERE status = 'PROCESSING' AND attempts >= ? AND claimed_at < ?
                      ORDER BY claimed_at
                      LIMIT ? FOR UPDATE SKIP LOCKED) lost
                WHERE g.request_id = lost.request_id
                """ + CLAIMED, claims, Timestamp.from(now), maxAttempts, Timestamp.from(staleBefore), limit);
    }

    @Override
    @Transactional
    public void keepAlive(Claim claim, Instant now) {
        jdbc.update("""
                UPDATE speaking_gradings SET claimed_at = ?
                WHERE request_id = ? AND status = 'PROCESSING' AND attempts = ?
                """, Timestamp.from(now), claim.requestId(), claim.attempt());
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<SpeechAnalysis> findAnalysis(UUID requestId, int position) {
        return jdbc.queryForList("""
                SELECT analysis::text FROM speaking_analyses WHERE request_id = ? AND position = ?
                """, String.class, requestId, position).stream().findFirst()
                .map(analysis -> read(analysis, SpeechAnalysis.class));
    }

    @Override
    @Transactional
    public void saveAnalysis(UUID requestId, int position, SpeechAnalysis analysis) {
        jdbc.update("""
                INSERT INTO speaking_analyses(request_id, position, analysis)
                SELECT request_id, ?, CAST(? AS JSONB) FROM speaking_gradings
                WHERE request_id = ? AND status = 'PROCESSING' FOR SHARE
                ON CONFLICT (request_id, position) DO NOTHING
                """, position, write(analysis), requestId);
    }

    @Override
    @Transactional
    public void retryAt(Claim claim, String failureCode, Instant nextAttempt) {
        jdbc.update("""
                UPDATE speaking_gradings SET status = 'PENDING', failure_code = ?, claimed_at = NULL, next_attempt_at = ?
                WHERE request_id = ? AND status = 'PROCESSING' AND attempts = ?
                """, failureCode, Timestamp.from(nextAttempt), claim.requestId(), claim.attempt());
    }

    @Override
    @Transactional
    public boolean finish(Claim claim, SpeakingGradeCompletedV1 result) {
        var data = result.data();
        int finished = jdbc.update("""
                UPDATE speaking_gradings SET status = ?, failure_code = ?, result = CAST(? AS JSONB), completed_at = ?,
                    claimed_at = NULL
                WHERE request_id = ? AND status = 'PROCESSING' AND attempts = ?
                """, data.status(), data.failureCode(), write(result), Timestamp.from(result.occurredAt()),
                claim.requestId(), claim.attempt());
        if (finished == 0) return false;
        jdbc.update("DELETE FROM speaking_analyses WHERE request_id = ?", claim.requestId());
        return publishResultAgain(claim.requestId());
    }

    @Override
    @Transactional
    public int deleteFinishedBefore(Instant cutoff, int limit) {
        return jdbc.update("""
                DELETE FROM speaking_gradings WHERE request_id IN (
                    SELECT request_id FROM speaking_gradings WHERE completed_at < ?
                    ORDER BY completed_at LIMIT ? FOR UPDATE SKIP LOCKED)
                """, Timestamp.from(cutoff), limit);
    }

    /** The causes are left out of the exceptions: their messages can quote what the learner said. */
    private <T> T read(String stored, Class<T> type) {
        try {
            return json.readValue(stored, type);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("A stored " + type.getSimpleName() + " cannot be read");
        }
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("A " + value.getClass().getSimpleName() + " cannot be written");
        }
    }
}
