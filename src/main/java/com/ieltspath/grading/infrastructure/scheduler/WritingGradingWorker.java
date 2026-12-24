package com.ieltspath.grading.infrastructure.scheduler;

import com.ieltspath.commonobservability.CorrelationIdFilter;
import com.ieltspath.grading.application.writing.port.WritingGradingStore;
import com.ieltspath.grading.application.writing.port.WritingGradingStore.Claim;
import com.ieltspath.grading.application.writing.service.WritingGradingPolicy;
import com.ieltspath.grading.application.writing.usecase.GradeWritingUseCase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Takes waiting essays and grades several at once. It claims only as many as it has free places for, so an essay never sits
 * claimed in memory while another instance is idle. On shutdown it stops claiming and lets the running gradings finish; one
 * that does not finish in time is taken over by another instance once its claim is stale.
 */
@Component
public class WritingGradingWorker implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(WritingGradingWorker.class);
    private static final int ABANDONED_BATCH = 20;

    private final WritingGradingStore gradings;
    private final GradeWritingUseCase grade;
    private final WritingGradingPolicy policy;
    private final boolean enabled;
    private final int concurrency;
    private final Duration staleAfter;
    private final Duration shutdownWait;
    private final Semaphore places;
    /** Waiting threads cost almost nothing; {@code places} is what limits the work. */
    private final ExecutorService threads = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("writing-grading-", 0).factory());
    private volatile boolean running;

    public WritingGradingWorker(WritingGradingStore gradings, GradeWritingUseCase grade, WritingGradingPolicy policy,
                                @Value("${grading.worker.enabled:true}") boolean enabled,
                                @Value("${grading.worker.concurrency:8}") int concurrency,
                                @Value("${grading.worker.stale-after:PT5M}") Duration staleAfter,
                                @Value("${grading.worker.shutdown-wait:PT45S}") Duration shutdownWait) {
        this.gradings = gradings;
        this.grade = grade;
        this.policy = policy;
        this.enabled = enabled;
        this.concurrency = concurrency;
        this.staleAfter = staleAfter;
        this.shutdownWait = shutdownWait;
        this.places = new Semaphore(concurrency);
    }

    @Scheduled(fixedDelayString = "${grading.worker.poll-ms:1000}")
    public void poll() {
        if (enabled && running) runDue();
    }

    /** Starts what is due now and returns how many gradings were started; it does not wait for them. */
    public int runDue() {
        Instant now = Instant.now();
        Instant staleBefore = now.minus(staleAfter);
        gradings.claimAbandoned(ABANDONED_BATCH, policy.maxAttempts(), now, staleBefore).forEach(grade::giveUp);
        int free = places.availablePermits();
        if (free == 0) return 0;
        List<Claim> claimed = gradings.claimDue(free, policy.maxAttempts(), now, staleBefore);
        for (Claim claim : claimed) {
            places.acquireUninterruptibly();
            threads.execute(() -> {
                try {
                    grade(claim);
                } finally {
                    places.release();
                }
            });
        }
        return claimed.size();
    }

    private void grade(Claim claim) {
        if (claim.correlationId() != null) MDC.put(CorrelationIdFilter.MDC_KEY, claim.correlationId());
        MDC.put("llmTask", "WRITING");
        MDC.put("submissionId", claim.request().data().subjectId().toString());
        try {
            grade.execute(claim);
        } catch (RuntimeException failure) {
            // Only the database can fail here: the claim goes stale and the grading is taken again.
            log.error("Writing grading could not be recorded: requestId={}, errorType={}", claim.requestId(),
                    failure.getClass().getSimpleName());
        } finally {
            MDC.clear();
        }
    }

    /** Waits until no grading runs on this instance; false when some still run after {@code wait}. */
    public boolean awaitIdle(Duration wait) throws InterruptedException {
        if (!places.tryAcquire(concurrency, wait.toMillis(), TimeUnit.MILLISECONDS)) return false;
        places.release(concurrency);
        return true;
    }

    @Override
    public void start() {
        running = true;
    }

    @Override
    public void stop() {
        running = false;
        try {
            if (!awaitIdle(shutdownWait)) log.warn("Stopping while Writing gradings are still running");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
