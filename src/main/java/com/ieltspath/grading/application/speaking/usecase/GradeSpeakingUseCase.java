package com.ieltspath.grading.application.speaking.usecase;

import com.ieltspath.events.grading.SpeakingGradeCompletedV1;
import com.ieltspath.grading.application.shared.exception.ContentUnavailableException;
import com.ieltspath.grading.application.shared.exception.LlmBusyException;
import com.ieltspath.grading.application.shared.exception.LlmUnavailableException;
import com.ieltspath.grading.application.shared.port.GradingContent;
import com.ieltspath.grading.application.speaking.exception.SpeakingGradingException;
import com.ieltspath.grading.application.speaking.exception.SpeechUnavailableException;
import com.ieltspath.grading.application.speaking.port.SpeakingGradingStore;
import com.ieltspath.grading.application.speaking.port.SpeakingGradingStore.Claim;
import com.ieltspath.grading.application.speaking.service.RecordingAnalyzer;
import com.ieltspath.grading.application.speaking.service.SpeakingGradeContractMapper;
import com.ieltspath.grading.application.speaking.service.SpeakingGrader;
import com.ieltspath.grading.application.speaking.service.SpeakingGradingPolicy;
import com.ieltspath.grading.application.speaking.service.SpeakingPromptAssembler;
import com.ieltspath.grading.application.speaking.service.SpeakingResultValidator;
import com.ieltspath.grading.domain.speaking.vo.SpeechAnalysis;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Grades one claimed request: analyses the recordings, then asks the model, with no transaction open meanwhile. A failure
 * that may pass is tried again with a growing delay; one that cannot pass, or the last allowed attempt, ends the grading as
 * FAILED. Either way the requester gets a result, so no learner waits for ever.
 */
@Service
public class GradeSpeakingUseCase {
    /** Waiting changes nothing for these. */
    private static final Set<String> FINAL_FAILURES = Set.of(SpeakingGradeCompletedV1.NOT_CONFIGURED,
            SpeakingGradeCompletedV1.NO_SPEECH, SpeakingGradeCompletedV1.RECORDING_UNAVAILABLE,
            SpeakingGradeCompletedV1.TRANSCRIPT_TOO_LONG);
    private static final String RUBRIC_TASK = "SPEAKING";
    private static final Logger log = LoggerFactory.getLogger(GradeSpeakingUseCase.class);

    private final SpeakingGradingStore gradings;
    private final RecordingAnalyzer recordings;
    private final SpeakingGrader grader;
    private final SpeakingGradeContractMapper mapper;
    private final GradingContent content;
    private final SpeakingGradingPolicy policy;
    private final MeterRegistry metrics;
    private final Clock clock;

    @Autowired
    public GradeSpeakingUseCase(SpeakingGradingStore gradings, RecordingAnalyzer recordings, SpeakingGrader grader,
                                SpeakingGradeContractMapper mapper, GradingContent content, SpeakingGradingPolicy policy,
                                MeterRegistry metrics) {
        this(gradings, recordings, grader, mapper, content, policy, metrics, Clock.systemUTC());
    }

    GradeSpeakingUseCase(SpeakingGradingStore gradings, RecordingAnalyzer recordings, SpeakingGrader grader,
                         SpeakingGradeContractMapper mapper, GradingContent content, SpeakingGradingPolicy policy,
                         MeterRegistry metrics, Clock clock) {
        this.gradings = gradings;
        this.recordings = recordings;
        this.grader = grader;
        this.mapper = mapper;
        this.content = content;
        this.policy = policy;
        this.metrics = metrics;
        this.clock = clock;
    }

    public void execute(Claim claim) {
        SpeakingGradeCompletedV1.Grade grade;
        try {
            grade = grade(claim);
        } catch (SpeakingGradingException failure) {
            failed(claim, failure.getCode(), false);
            return;
        } catch (SpeechUnavailableException failure) {
            // An unreadable file or a refused key stays what it is; anything else of the speech service may pass.
            failed(claim, SpeakingGradeCompletedV1.SPEECH_FAILED, !failure.isRetryable());
            return;
        } catch (SpeakingPromptAssembler.TranscriptTooLongException failure) {
            failed(claim, SpeakingGradeCompletedV1.TRANSCRIPT_TOO_LONG, true);
            return;
        } catch (SpeakingPromptAssembler.UnusableRubricException failure) {
            failed(claim, SpeakingGradeCompletedV1.RUBRIC_UNAVAILABLE, true);
            return;
        } catch (ContentUnavailableException failure) {
            failed(claim, SpeakingGradeCompletedV1.RUBRIC_UNAVAILABLE, false);
            return;
        } catch (LlmBusyException | LlmUnavailableException failure) {
            failed(claim, SpeakingGradeCompletedV1.LLM_FAILED, false);
            return;
        } catch (SpeakingResultValidator.InvalidSpeakingGradeException failure) {
            failed(claim, SpeakingGradeCompletedV1.INVALID_RESULT, false);
            return;
        } catch (RuntimeException unexpected) {
            // The message is left out: it could carry the learner's words.
            log.error("Speaking grading failed unexpectedly: requestId={}, attempt={}, errorType={}", claim.requestId(),
                    claim.attempt(), unexpected.getClass().getSimpleName());
            failed(claim, SpeakingGradeCompletedV1.GRADING_FAILED, false);
            return;
        }
        finish(claim, SpeakingGradeCompletedV1.GRADED, null, grade);
    }

    /** Ends a grading whose last attempt stopped without an answer (the instance died, or a call never returned). */
    public void giveUp(Claim claim) {
        finish(claim, SpeakingGradeCompletedV1.FAILED, SpeakingGradeCompletedV1.GRADING_FAILED, null);
    }

    private SpeakingGradeCompletedV1.Grade grade(Claim claim) {
        if (!recordings.available() || !grader.available()) {
            throw new SpeakingGradingException(SpeakingGradeCompletedV1.NOT_CONFIGURED);
        }
        var data = claim.request().data();
        var rubric = content.getActiveRubric(RUBRIC_TASK);
        long begun = System.nanoTime();
        List<SpeechAnalysis> analyses = recordings.analyze(claim);
        record("analysis", begun);
        if (analyses.stream().allMatch(SpeechAnalysis::isEmpty)) {
            throw new SpeakingGradingException(SpeakingGradeCompletedV1.NO_SPEECH);
        }
        var input = mapper.toInput(data, analyses);
        var prepared = grader.prepare(rubric, input);
        begun = System.nanoTime();
        var assembled = grader.grade(prepared, input);
        record("grading", begun);
        return mapper.toContract(assembled, prepared, data.overallBandRequired());
    }

    private void record(String stage, long begun) {
        metrics.timer("grading.speaking.stage", "stage", stage).record(Duration.ofNanos(System.nanoTime() - begun));
    }

    private void failed(Claim claim, String code, boolean permanent) {
        if (permanent || FINAL_FAILURES.contains(code) || claim.attempt() >= policy.maxAttempts()) {
            finish(claim, SpeakingGradeCompletedV1.FAILED, code, null);
            return;
        }
        gradings.retryAt(claim, code, clock.instant().plus(policy.delayAfter(claim.attempt())));
        log.warn("Speaking grading will be tried again: requestId={}, attempt={}, code={}", claim.requestId(),
                claim.attempt(), code);
        metrics.counter("grading.speaking.retries", "code", code).increment();
    }

    private void finish(Claim claim, String status, String failureCode, SpeakingGradeCompletedV1.Grade grade) {
        Instant now = clock.instant();
        var data = claim.request().data();
        var result = new SpeakingGradeCompletedV1(UUID.randomUUID(), SpeakingGradeCompletedV1.EVENT_TYPE, now,
                SpeakingGradeCompletedV1.SOURCE, new SpeakingGradeCompletedV1.Data(claim.requestId(), data.requester(),
                data.subjectId(), data.groupId(), data.userId(), status, failureCode, grade));
        if (!gradings.finish(claim, result)) {
            log.warn("Speaking grading result dropped, the claim was lost: requestId={}, attempt={}", claim.requestId(),
                    claim.attempt());
            return;
        }
        log.info("Speaking grading finished: requestId={}, requester={}, status={}, code={}, attempt={}",
                claim.requestId(), data.requester(), status, failureCode == null ? "-" : failureCode, claim.attempt());
        metrics.counter("grading.speaking.results", "requester", data.requester(), "outcome",
                failureCode == null ? status : failureCode).increment();
    }
}
