package com.ieltspath.grading.infrastructure.scheduler;

import com.ieltspath.commonobservability.CorrelationIdFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Takes waiting gradings and works on several at once. It claims only as many as it has free places for, so a grading never
 * sits claimed in memory while another instance is idle. On shutdown it stops claiming and lets the running gradings finish;
 * one that does not finish in time is taken over by another instance once its claim is stale.
 *
 * @param <C> a claimed grading of one skill
 */
abstract class GradingWorker<C> implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(GradingWorker.class);
    private static final int ABANDONED_BATCH = 20;

    /**
     * @param staleAfter   a claim older than this belongs to an instance that has stopped
     * @param shutdownWait how long a stopping instance waits for its running gradings
     */
    record Settings(boolean enabled, int concurrency, Duration staleAfter, Duration shutdownWait) { }

    private final String skill;
    private final Settings settings;
    private final Semaphore places;
    /** Waiting threads cost almost nothing; {@code places} is what limits the work. */
    private final ExecutorService threads;
    private volatile boolean running;

    GradingWorker(String skill, Settings settings) {
        this.skill = skill;
        this.settings = settings;
        this.places = new Semaphore(settings.concurrency());
        this.threads = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name(skill.toLowerCase(Locale.ROOT) + "-grading-", 0).factory());
    }

    abstract List<C> claimDue(int limit, Instant now, Instant staleBefore);

    abstract List<C> claimAbandoned(int limit, Instant now, Instant staleBefore);

    abstract void grade(C claim);

    abstract void giveUp(C claim);

    abstract UUID requestId(C claim);

    abstract UUID subjectId(C claim);

    abstract String correlationId(C claim);

    @Scheduled(fixedDelayString = "${grading.worker.poll-ms:1000}")
    public void poll() {
        if (settings.enabled() && running) runDue();
    }

    /** Starts what is due now and returns how many gradings were started; it does not wait for them. */
    public int runDue() {
        Instant now = Instant.now();
        Instant staleBefore = now.minus(settings.staleAfter());
        claimAbandoned(ABANDONED_BATCH, now, staleBefore).forEach(this::giveUp);
        int free = places.availablePermits();
        if (free == 0) return 0;
        List<C> claimed = claimDue(free, now, staleBefore);
        for (C claim : claimed) {
            places.acquireUninterruptibly();
            threads.execute(() -> {
                try {
                    run(claim);
                } finally {
                    places.release();
                }
            });
        }
        return claimed.size();
    }

    private void run(C claim) {
        if (correlationId(claim) != null) MDC.put(CorrelationIdFilter.MDC_KEY, correlationId(claim));
        MDC.put("llmTask", skill);
        MDC.put("submissionId", subjectId(claim).toString());
        try {
            grade(claim);
        } catch (RuntimeException failure) {
            // Only the database can fail here: the claim goes stale and the grading is taken again.
            log.error("{} grading could not be recorded: requestId={}, errorType={}", skill, requestId(claim),
                    failure.getClass().getSimpleName());
        } finally {
            MDC.clear();
        }
    }

    /** Waits until no grading runs on this instance; false when some still run after {@code wait}. */
    public boolean awaitIdle(Duration wait) throws InterruptedException {
        if (!places.tryAcquire(settings.concurrency(), wait.toMillis(), TimeUnit.MILLISECONDS)) return false;
        places.release(settings.concurrency());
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
            if (!awaitIdle(settings.shutdownWait())) log.warn("Stopping while {} gradings are still running", skill);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
