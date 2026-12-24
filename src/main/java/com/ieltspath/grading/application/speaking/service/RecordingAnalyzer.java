package com.ieltspath.grading.application.speaking.service;

import com.ieltspath.commonstorage.ObjectStorage;
import com.ieltspath.commonstorage.StorageException;
import com.ieltspath.events.grading.SpeakingGradeCompletedV1;
import com.ieltspath.events.grading.SpeakingGradeRequestedV1.Recording;
import com.ieltspath.grading.application.speaking.exception.SpeakingGradingException;
import com.ieltspath.grading.application.speaking.exception.SpeechUnavailableException;
import com.ieltspath.grading.application.speaking.port.SpeakingGradingStore;
import com.ieltspath.grading.application.speaking.port.SpeakingGradingStore.Claim;
import com.ieltspath.grading.application.speaking.port.SpeechAnalysisClient;
import com.ieltspath.grading.domain.speaking.vo.SpeechAnalysis;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Turns the recordings of a request into transcripts and pronunciation scores. They are analysed at the same time
 * ({@code analysisParallelism} at once, and the speech client's own cap bounds all analyses together). Each finished
 * analysis is stored, so when one recording fails the others are not analysed again on the next attempt.
 */
@Component
public class RecordingAnalyzer {
    private static final Logger log = LoggerFactory.getLogger(RecordingAnalyzer.class);
    /** Waiting threads cost almost nothing; the settings and the speech client limit how many analyses run at once. */
    private static final ExecutorService ANALYSES = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("speaking-analyse-", 0).factory());

    private final SpeakingGradingStore gradings;
    private final ObjectStorage storage;
    private final SpeechAnalysisClient speech;
    private final SpeakingSettings settings;

    public RecordingAnalyzer(SpeakingGradingStore gradings, ObjectStorage storage, SpeechAnalysisClient speech,
                             SpeakingSettings settings) {
        this.gradings = gradings;
        this.storage = storage;
        this.speech = speech;
        this.settings = settings;
    }

    public boolean available() {
        return speech.available();
    }

    /**
     * The analyses in the order of the recordings. Every one is waited for, so none is left running unseen; the failure
     * thrown is the first in that order.
     */
    public List<SpeechAnalysis> analyze(Claim claim) {
        List<Recording> recordings = claim.request().data().recordings();
        Semaphore atOnce = new Semaphore(settings.analysisParallelism());
        List<CompletableFuture<SpeechAnalysis>> started = new ArrayList<>();
        for (int position = 0; position < recordings.size(); position++) {
            int place = position;
            started.add(CompletableFuture.supplyAsync(() -> analyzeOne(claim, place, recordings.get(place), atOnce), ANALYSES));
        }
        List<SpeechAnalysis> analyses = new ArrayList<>();
        RuntimeException failure = null;
        for (CompletableFuture<SpeechAnalysis> future : started) {
            try {
                analyses.add(future.join());
            } catch (CompletionException exception) {
                RuntimeException cause = exception.getCause() instanceof RuntimeException runtime ? runtime : exception;
                if (failure == null) failure = cause;
                else if (failure != cause) failure.addSuppressed(cause);
            }
        }
        if (failure != null) throw failure;
        return analyses;
    }

    private SpeechAnalysis analyzeOne(Claim claim, int position, Recording recording, Semaphore atOnce) {
        atOnce.acquireUninterruptibly();
        try {
            var stored = gradings.findAnalysis(claim.requestId(), position);
            if (stored.isPresent()) return stored.get();
            byte[] wav = download(recording.objectKey());
            long begun = System.nanoTime();
            String outcome = "failed";
            SpeechAnalysis analysis;
            try {
                analysis = speech.analyze(wav, null);
                outcome = "ok";
            } catch (SpeechUnavailableException failure) {
                outcome = failure.getMessage();
                throw failure;
            } finally {
                // The time includes waiting for a free place in the speech client.
                log.info("Speech analysis done: requestId={}, part={}, question={}, audioBytes={}, analysisMs={}, outcome={}",
                        claim.requestId(), recording.partNo(), recording.questionNo(), wav.length,
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begun), outcome);
            }
            gradings.saveAnalysis(claim.requestId(), position, analysis);
            return analysis;
        } finally {
            atOnce.release();
        }
    }

    /**
     * A wrong key or bucket also answers "not found", so a recording is only believed to be gone once the storage confirms
     * it. Any other storage failure is thrown as it is and tried again.
     */
    private byte[] download(String key) {
        try {
            return storage.download(settings.bucket(), key);
        } catch (StorageException failure) {
            if (failure.reason() == StorageException.Reason.NOT_FOUND && !storage.exists(settings.bucket(), key)) {
                throw new SpeakingGradingException(SpeakingGradeCompletedV1.RECORDING_UNAVAILABLE);
            }
            throw failure;
        }
    }
}
