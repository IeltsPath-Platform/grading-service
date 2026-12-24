package com.ieltspath.grading.application.writing.port;

import com.ieltspath.events.grading.WritingGradingCompletedV1;
import com.ieltspath.events.grading.WritingGradingRequestedV1;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The waiting, running and finished Writing gradings. Every method is one short transaction; none is open while the model
 * is called.
 */
public interface WritingGradingStore {
    /**
     * A grading this instance may work on. {@code attempt} counts the claims so far and guards every write: once another
     * instance has taken the grading over, the writes of the earlier claim change nothing.
     *
     * @param quotaDay the day whose allowance this grading already used, null when it has used none
     */
    record Claim(WritingGradingRequestedV1 request, int attempt, LocalDate quotaDay, String correlationId) {
        public UUID requestId() {
            return request.eventId();
        }
    }

    /** Stores a new request; false when it is already known. */
    boolean accept(WritingGradingRequestedV1 request, String correlationId, String traceContext);

    /** Publishes the result of a finished grading again; false when it is not finished. */
    boolean publishResultAgain(UUID requestId);

    /** Takes gradings that are due, and those whose claim is older than {@code staleBefore}. */
    List<Claim> claimDue(int limit, int maxAttempts, Instant now, Instant staleBefore);

    /** Takes gradings whose last allowed attempt never finished, so that they can be ended as failed. */
    List<Claim> claimAbandoned(int limit, int maxAttempts, Instant now, Instant staleBefore);

    /** Uses one unit of the learner's allowance for the day; false when none is left. The unit is kept with the grading. */
    boolean useDailyAllowance(Claim claim, LocalDate day, int limit);

    /** Puts the grading back in the queue; it keeps the allowance it has used. */
    void retryAt(Claim claim, String failureCode, Instant nextAttempt);

    /**
     * Ends the grading and records its result for publishing. A failed grading gives its allowance back. False when the
     * claim was lost, in which case nothing is written.
     */
    boolean finish(Claim claim, WritingGradingCompletedV1 result);

    /** Deletes up to {@code limit} gradings that finished before {@code cutoff}. */
    int deleteFinishedBefore(Instant cutoff, int limit);
}
