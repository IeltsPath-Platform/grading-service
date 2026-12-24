package com.ieltspath.grading.application.speaking.port;

import com.ieltspath.events.grading.SpeakingGradeCompletedV1;
import com.ieltspath.events.grading.SpeakingGradeRequestedV1;
import com.ieltspath.grading.domain.speaking.vo.SpeechAnalysis;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The waiting, running and finished Speaking gradings. Every method is one short transaction; none is open while a
 * recording is analysed or the model is called.
 */
public interface SpeakingGradingStore {
    /**
     * A grading this instance may work on. {@code attempt} counts the claims so far and guards every write: once another
     * instance has taken the grading over, the writes of the earlier claim change nothing.
     */
    record Claim(SpeakingGradeRequestedV1 request, int attempt, String correlationId) {
        public UUID requestId() {
            return request.eventId();
        }
    }

    /** Stores a new request; false when it is already known. */
    boolean accept(SpeakingGradeRequestedV1 request, String correlationId, String traceContext);

    /** Publishes the result of a finished grading again; false when it is not finished. */
    boolean publishResultAgain(UUID requestId);

    /** Takes gradings that are due, and those whose claim is older than {@code staleBefore}. */
    List<Claim> claimDue(int limit, int maxAttempts, Instant now, Instant staleBefore);

    /** Takes gradings whose last allowed attempt never finished, so that they can be ended as failed. */
    List<Claim> claimAbandoned(int limit, int maxAttempts, Instant now, Instant staleBefore);

    /** Renews the claim, so a grading that takes long is not taken over while it is worked on. */
    void keepAlive(Claim claim, Instant now);

    /** The analysis of a recording an earlier attempt finished; {@code position} is its place in the request. */
    Optional<SpeechAnalysis> findAnalysis(UUID requestId, int position);

    /** Keeps the analysis of a recording until the grading ends; nothing is kept for a grading that is gone. */
    void saveAnalysis(UUID requestId, int position, SpeechAnalysis analysis);

    /** Puts the grading back in the queue. */
    void retryAt(Claim claim, String failureCode, Instant nextAttempt);

    /**
     * Ends the grading, records its result for publishing and drops the analyses. False when the claim was lost, in which
     * case nothing is written.
     */
    boolean finish(Claim claim, SpeakingGradeCompletedV1 result);

    /** Deletes up to {@code limit} gradings that finished before {@code cutoff}. */
    int deleteFinishedBefore(Instant cutoff, int limit);
}
