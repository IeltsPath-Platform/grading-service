package com.ieltspath.grading.infrastructure.scheduler;

import com.ieltspath.grading.application.writing.port.WritingGradingStore;
import com.ieltspath.grading.application.writing.port.WritingGradingStore.Claim;
import com.ieltspath.grading.application.writing.service.WritingGradingPolicy;
import com.ieltspath.grading.application.writing.usecase.GradeWritingUseCase;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Grades the waiting essays. */
@Component
public class WritingGradingWorker extends GradingWorker<Claim> {
    private final WritingGradingStore gradings;
    private final GradeWritingUseCase grade;
    private final WritingGradingPolicy policy;

    public WritingGradingWorker(WritingGradingStore gradings, GradeWritingUseCase grade, WritingGradingPolicy policy,
                                @Value("${grading.worker.enabled:true}") boolean enabled,
                                @Value("${grading.worker.concurrency:8}") int concurrency,
                                @Value("${grading.worker.stale-after:PT5M}") Duration staleAfter,
                                @Value("${grading.worker.shutdown-wait:PT45S}") Duration shutdownWait) {
        super("WRITING", new Settings(enabled, concurrency, staleAfter, shutdownWait));
        this.gradings = gradings;
        this.grade = grade;
        this.policy = policy;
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
        grade.execute(claim);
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
