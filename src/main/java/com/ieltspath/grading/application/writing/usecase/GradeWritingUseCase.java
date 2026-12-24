package com.ieltspath.grading.application.writing.usecase;

import com.ieltspath.events.grading.WritingGradingCompletedV1;
import com.ieltspath.grading.application.shared.exception.LlmBusyException;
import com.ieltspath.grading.application.shared.port.PremiumLookup;
import com.ieltspath.grading.application.writing.exception.WritingGradingException;
import com.ieltspath.grading.application.writing.port.WritingGradingStore;
import com.ieltspath.grading.application.writing.port.WritingGradingStore.Claim;
import com.ieltspath.grading.application.writing.service.EssayGrader;
import com.ieltspath.grading.application.writing.service.WritingGradeContractMapper;
import com.ieltspath.grading.application.writing.service.WritingGradingPolicy;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Set;
import java.util.UUID;

/**
 * Grades one claimed essay, with no transaction open while the model answers. A failure that may pass is tried again with a
 * growing delay; one that cannot pass, or the last allowed attempt, ends the grading as FAILED. Either way the requester
 * gets a result, so no essay waits for ever.
 */
@Service
public class GradeWritingUseCase {
    public static final String DAILY_LIMIT_REACHED = "DAILY_LIMIT_REACHED";
    public static final String GRADING_ABANDONED = "GRADING_ABANDONED";
    static final String GRADING_FAILED = "GRADING_FAILED";
    static final String NOT_CONFIGURED = "NOT_CONFIGURED";
    static final String LLM_BUSY = "LLM_BUSY";
    /** Waiting changes nothing for these. */
    private static final Set<String> FINAL_FAILURES = Set.of(DAILY_LIMIT_REACHED, "INVALID_PROMPT", NOT_CONFIGURED);
    private static final Logger log = LoggerFactory.getLogger(GradeWritingUseCase.class);

    private final WritingGradingStore gradings;
    private final EssayGrader grader;
    private final WritingGradeContractMapper mapper;
    private final PremiumLookup premium;
    private final WritingGradingPolicy policy;
    private final MeterRegistry metrics;
    private final Clock clock;

    @Autowired
    public GradeWritingUseCase(WritingGradingStore gradings, EssayGrader grader, WritingGradeContractMapper mapper,
                               PremiumLookup premium, WritingGradingPolicy policy, MeterRegistry metrics) {
        this(gradings, grader, mapper, premium, policy, metrics, Clock.systemUTC());
    }

    GradeWritingUseCase(WritingGradingStore gradings, EssayGrader grader, WritingGradeContractMapper mapper,
                        PremiumLookup premium, WritingGradingPolicy policy, MeterRegistry metrics, Clock clock) {
        this.gradings = gradings;
        this.grader = grader;
        this.mapper = mapper;
        this.premium = premium;
        this.policy = policy;
        this.metrics = metrics;
        this.clock = clock;
    }

    public void execute(Claim claim) {
        EssayGrader.GradedEssay graded;
        try {
            if (!grader.available()) throw new WritingGradingException(NOT_CONFIGURED);
            if (!allowanceTaken(claim)) throw new WritingGradingException(DAILY_LIMIT_REACHED);
            var data = claim.request().data();
            graded = grader.grade(mapper.toPrompt(data.prompt()), data.essayText());
        } catch (WritingGradingException failure) {
            failed(claim, failure.getCode());
            return;
        } catch (LlmBusyException busy) {
            failed(claim, LLM_BUSY);
            return;
        } catch (RuntimeException unexpected) {
            log.error("Writing grading failed unexpectedly: requestId={}, attempt={}, errorType={}", claim.requestId(),
                    claim.attempt(), unexpected.getClass().getSimpleName());
            failed(claim, GRADING_FAILED);
            return;
        }
        finish(claim, WritingGradingCompletedV1.GRADED, null, graded);
    }

    /** Ends a grading whose last attempt stopped without an answer (the instance died, or the call never returned). */
    public void giveUp(Claim claim) {
        finish(claim, WritingGradingCompletedV1.FAILED, GRADING_ABANDONED, null);
    }

    /** A grading tried again keeps the unit it took the first time, so one essay never costs two. */
    private boolean allowanceTaken(Claim claim) {
        if (!claim.request().data().countsAgainstDailyLimit() || claim.quotaDay() != null) return true;
        LocalDate today = LocalDate.now(clock.withZone(policy.quotaZone()));
        int limit = policy.dailyLimit(premium.premium(claim.request().data().userId()));
        return gradings.useDailyAllowance(claim, today, limit);
    }

    private void failed(Claim claim, String code) {
        if (FINAL_FAILURES.contains(code) || claim.attempt() >= policy.maxAttempts()) {
            finish(claim, WritingGradingCompletedV1.FAILED, code, null);
            return;
        }
        gradings.retryAt(claim, code, clock.instant().plus(policy.delayAfter(claim.attempt())));
        log.warn("Writing grading will be tried again: requestId={}, attempt={}, code={}", claim.requestId(),
                claim.attempt(), code);
        metrics.counter("grading.writing.retries", "code", code).increment();
    }

    private void finish(Claim claim, String status, String failureCode, EssayGrader.GradedEssay graded) {
        Instant now = clock.instant();
        var data = claim.request().data();
        var result = new WritingGradingCompletedV1(UUID.randomUUID(), WritingGradingCompletedV1.EVENT_TYPE, now,
                WritingGradingCompletedV1.SOURCE, new WritingGradingCompletedV1.Data(claim.requestId(), data.requester(),
                data.subjectId(), data.groupId(), data.userId(), status, failureCode,
                graded == null ? null : graded.promptVersion(),
                graded == null ? null : mapper.toContract(graded.grade())));
        if (!gradings.finish(claim, result)) {
            log.warn("Writing grading result dropped, the claim was lost: requestId={}, attempt={}", claim.requestId(),
                    claim.attempt());
            return;
        }
        log.info("Writing grading finished: requestId={}, requester={}, status={}, code={}, attempt={}", claim.requestId(),
                data.requester(), status, failureCode == null ? "-" : failureCode, claim.attempt());
        metrics.counter("grading.writing.results", "requester", data.requester(), "outcome",
                failureCode == null ? status : failureCode).increment();
    }
}
