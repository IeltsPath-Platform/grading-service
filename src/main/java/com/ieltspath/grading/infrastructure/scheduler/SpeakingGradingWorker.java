package com.ieltspath.grading.infrastructure.scheduler;

import com.ieltspath.grading.application.speaking.port.SpeakingGradingStore;
import com.ieltspath.grading.application.speaking.port.SpeakingGradingStore.Claim;
import com.ieltspath.grading.application.speaking.service.SpeakingGradingPolicy;
import com.ieltspath.grading.application.speaking.usecase.GradeSpeakingUseCase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Grades the waiting Speaking answers. How long one takes depends on the recordings, so the claim of a running grading is
 * renewed: a short {@code stale-after} then hands over the work of a stopped instance quickly without ever taking a long
 * grading away from a living one. A grading that runs longer than {@code max-duration} is no longer renewed.
 */
@Component
public class SpeakingGradingWorker extends GradingWorker<Claim> {
    private static final Logger log = LoggerFactory.getLogger(SpeakingGradingWorker.class);

    private final SpeakingGradingStore gradings;
    private final GradeSpeakingUseCase grade;
    private final SpeakingGradingPolicy policy;
    private final Duration maxDuration;
    private final Map<Claim, Instant> inWork = new ConcurrentHashMap<>();

    public SpeakingGradingWorker(SpeakingGradingStore gradings, GradeSpeakingUseCase grade, SpeakingGradingPolicy policy,
                                 @Value("${grading.speaking-worker.enabled:true}") boolean enabled,
                                 @Value("${grading.speaking-worker.concurrency:4}") int concurrency,
                                 @Value("${grading.speaking-worker.stale-after:PT2M}") Duration staleAfter,
                                 @Value("${grading.speaking-worker.max-duration:PT15M}") Duration maxDuration,
                                 @Value("${grading.speaking-worker.shutdown-wait:PT45S}") Duration shutdownWait) {
        super("SPEAKING", new Settings(enabled, concurrency, staleAfter, shutdownWait));
        this.gradings = gradings;
        this.grade = grade;
        this.policy = policy;
        this.maxDuration = maxDuration;
    }

    @Scheduled(fixedDelayString = "${grading.speaking-worker.keep-alive-ms:20000}")
    public void keepClaimsAlive() {
        Instant now = Instant.now();
        inWork.forEach((claim, since) -> {
            if (since.plus(maxDuration).isBefore(now)) return;
            try {
                gradings.keepAlive(claim, now);
            } catch (RuntimeException failure) {
                log.warn("Speaking grading claim not renewed: requestId={}, errorType={}", claim.requestId(),
                        failure.getClass().getSimpleName());
            }
        });
    }

    @Override
    List<Claim> claimDue(int limit, Instant now, Instant staleBefore) {
        return gradings.claimDue(limit, policy.maxAttempts(), now, staleBefore);
    }

    @Override
    List<Claim> claimAbandoned(int limit, Instant now, Instant staleBefore) {
        return gradings.claimAbandoned(limit, policy.maxAttempts(), now, staleBefore);
    }

    @Override
    void grade(Claim claim) {
        inWork.put(claim, Instant.now());
        try {
            grade.execute(claim);
        } finally {
            inWork.remove(claim);
        }
    }

    @Override
    void giveUp(Claim claim) {
        grade.giveUp(claim);
    }

    @Override
    UUID requestId(Claim claim) {
        return claim.requestId();
    }

    @Override
    UUID subjectId(Claim claim) {
        return claim.request().data().subjectId();
    }

    @Override
    String correlationId(Claim claim) {
        return claim.correlationId();
    }
}
