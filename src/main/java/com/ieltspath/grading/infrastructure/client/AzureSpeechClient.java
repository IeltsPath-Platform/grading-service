package com.ieltspath.grading.infrastructure.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ieltspath.grading.application.speaking.exception.SpeechUnavailableException;
import com.ieltspath.grading.application.speaking.port.SpeechAnalysisClient;
import com.ieltspath.grading.application.speaking.service.WavFormat;
import com.ieltspath.grading.domain.speaking.vo.SpeechAnalysis;
import com.microsoft.cognitiveservices.speech.AutoDetectSourceLanguageConfig;
import com.microsoft.cognitiveservices.speech.AutoDetectSourceLanguageResult;
import com.microsoft.cognitiveservices.speech.CancellationDetails;
import com.microsoft.cognitiveservices.speech.CancellationErrorCode;
import com.microsoft.cognitiveservices.speech.CancellationReason;
import com.microsoft.cognitiveservices.speech.OutputFormat;
import com.microsoft.cognitiveservices.speech.PronunciationAssessmentConfig;
import com.microsoft.cognitiveservices.speech.PronunciationAssessmentGradingSystem;
import com.microsoft.cognitiveservices.speech.PronunciationAssessmentGranularity;
import com.microsoft.cognitiveservices.speech.PropertyId;
import com.microsoft.cognitiveservices.speech.ResultReason;
import com.microsoft.cognitiveservices.speech.SpeechConfig;
import com.microsoft.cognitiveservices.speech.SpeechRecognizer;
import com.microsoft.cognitiveservices.speech.audio.AudioConfig;
import com.microsoft.cognitiveservices.speech.audio.AudioInputStream;
import com.microsoft.cognitiveservices.speech.audio.AudioStreamFormat;
import com.microsoft.cognitiveservices.speech.audio.PushAudioInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Analyses one recording with Azure Speech in a single continuous run, without a reference text: the transcript and the
 * pronunciation scores come back together, for a recording of any length. The recording is pushed through a stream, so
 * nothing with the learner's voice is written to disk. Every failure is a {@link SpeechUnavailableException}; the codes
 * name the cause and the {@code retryable} flag says whether trying again can help. Retrying is the caller's job, except
 * for a request the service refused because too many were running: that one is sent again here after a short wait, since a
 * caller would have to analyse every recording of the submission again.
 *
 * <p>This is not wrapped in {@code ResilientCall}: that guards HTTP calls made through Spring, and the SDK opens its own
 * connection. What it needs instead is a cap on analyses at once ({@code maxConcurrent}), because the service limits
 * concurrent requests.
 */
@Component
public class AzureSpeechClient implements SpeechAnalysisClient {
    private static final Logger log = LoggerFactory.getLogger(AzureSpeechClient.class);
    /** Causes that will not change on a second try: the key is refused or the request itself is wrong. */
    private static final Set<CancellationErrorCode> PERMANENT = Set.of(CancellationErrorCode.AuthenticationFailure,
            CancellationErrorCode.BadRequest, CancellationErrorCode.Forbidden);

    /**
     * The languages a recording is identified between: the one being taught and the one learners slip into. Only these two
     * are offered, so a recording is never "identified" as a language the service has no reason to expect.
     */
    private static final List<String> IDENTIFIED_LANGUAGES = List.of("en-US", "vi-VN");
    /** Identification looks at the start of the recording only, so only the first seconds are sent for it. */
    private static final int IDENTIFICATION_BYTES = WavFormat.SAMPLE_RATE * 2 * 10;

    /** The waits before a request refused as one too many is sent again. The analysis keeps its slot meanwhile. */
    private static final List<Duration> REFUSED_WAITS = List.of(Duration.ofSeconds(1), Duration.ofSeconds(2),
            Duration.ofSeconds(4), Duration.ofSeconds(8), Duration.ofSeconds(15));

    private final AzureSpeechSettings settings;
    private final AzureSpeechResultParser parser;
    private final Semaphore slots;

    @Autowired
    public AzureSpeechClient(AzureSpeechSettings settings, ObjectMapper json) {
        this(settings, new AzureSpeechResultParser(json));
    }

    AzureSpeechClient(AzureSpeechSettings settings, AzureSpeechResultParser parser) {
        this.settings = settings;
        this.parser = parser;
        this.slots = new Semaphore(settings.maxConcurrent());
    }

    @Override
    public boolean available() {
        return settings.configured();
    }

    @Override
    public SpeechAnalysis analyze(byte[] wav, String locale) {
        if (!available()) throw new SpeechUnavailableException("SPEECH_NOT_CONFIGURED", false);
        byte[] pcm;
        try {
            pcm = WavFormat.pcm(wav);
        } catch (IllegalArgumentException unsuitable) {
            throw new SpeechUnavailableException("RECORDING_FORMAT_UNSUPPORTED", false);
        }
        String language = locale == null || locale.isBlank() ? settings.locale() : locale;
        acquireSlot();
        try {
            String spoken = identified(pcm);
            List<String> heard = whenAccepted(() -> recognize(pcm, language), REFUSED_WAITS);
            return parser.parse("[" + String.join(",", heard) + "]").withLanguage(spoken);
        } finally {
            slots.release();
        }
    }

    /** The language of the recording; unknown, not a failure, when the service keeps refusing the request. */
    private String identified(byte[] pcm) {
        try {
            return whenAccepted(() -> identifyLanguage(pcm), REFUSED_WAITS);
        } catch (TooManyRequestsException refused) {
            return null;
        }
    }

    /** The service refused a request because the resource had too many running. */
    static final class TooManyRequestsException extends SpeechUnavailableException {
        private static final long serialVersionUID = 1L;

        TooManyRequestsException() {
            super("SPEECH_UNAVAILABLE_" + CancellationErrorCode.TooManyRequests.name(), true);
        }
    }

    /** Makes the request, and makes it again after each wait while the service refuses it as one too many. */
    static <T> T whenAccepted(Supplier<T> request, List<Duration> waits) {
        for (int tries = 0; ; tries++) {
            try {
                return request.get();
            } catch (TooManyRequestsException refused) {
                if (tries >= waits.size()) throw refused;
                // Requests refused together must not come back together, so each wait is up to half as long again.
                long millis = waits.get(tries).toMillis();
                try {
                    Thread.sleep(millis + ThreadLocalRandom.current().nextLong(millis / 2 + 1));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new SpeechUnavailableException("SPEECH_INTERRUPTED", true);
                }
            }
        }
    }

    private void acquireSlot() {
        try {
            if (!slots.tryAcquire(settings.timeoutSeconds(), TimeUnit.SECONDS)) {
                throw new SpeechUnavailableException("SPEECH_BUSY", true);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SpeechUnavailableException("SPEECH_INTERRUPTED", true);
        }
    }

    /**
     * The language the start of the recording is in, or null when the service could not tell (silence, no match, any
     * failure). It never fails the analysis: not knowing the language only means nothing is said about it. Without this the
     * recognition below, which is fixed to one language, turns speech in another language into English-looking words and
     * scores them as if they were English.
     */
    private String identifyLanguage(byte[] pcm) {
        byte[] start = Arrays.copyOf(pcm, Math.min(pcm.length, IDENTIFICATION_BYTES));
        try (SpeechConfig config = SpeechConfig.fromSubscription(settings.key(), settings.region());
             AutoDetectSourceLanguageConfig candidates = AutoDetectSourceLanguageConfig.fromLanguages(IDENTIFIED_LANGUAGES);
             PushAudioInputStream stream = AudioInputStream.createPushStream(
                     AudioStreamFormat.getWaveFormatPCM(WavFormat.SAMPLE_RATE, (short) 16, (short) 1));
             AudioConfig audio = AudioConfig.fromStreamInput(stream);
             SpeechRecognizer recognizer = new SpeechRecognizer(config, candidates, audio)) {
            stream.write(start);
            stream.close();
            var result = recognizer.recognizeOnceAsync().get(settings.timeoutSeconds(), TimeUnit.SECONDS);
            if (result.getReason() != ResultReason.RecognizedSpeech) {
                // Why it gave no answer: a refusal names its code (such as too many requests), no match means no speech was heard.
                CancellationErrorCode refusal = result.getReason() == ResultReason.Canceled
                        ? CancellationDetails.fromResult(result).getErrorCode() : null;
                log.info("Speech language not identified: {}",
                        refusal == null ? result.getReason().name() : "Canceled/" + refusal);
                if (refusal == CancellationErrorCode.TooManyRequests) throw new TooManyRequestsException();
                return null;
            }
            String identified = AutoDetectSourceLanguageResult.fromResult(result).getLanguage();
            log.info("Speech language identified: {}", identified == null || identified.isBlank() ? "unknown" : identified);
            return identified;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SpeechUnavailableException("SPEECH_INTERRUPTED", true);
        } catch (TooManyRequestsException refused) {
            throw refused;
        } catch (ExecutionException | TimeoutException | RuntimeException | LinkageError failure) {
            // Only the type is logged: the message of an SDK error can carry detail of the request.
            log.warn("Speech language identification skipped: {}", failure.getClass().getSimpleName());
            return null;
        }
    }

    /** The detailed JSON of each stretch of speech, in order. */
    private List<String> recognize(byte[] pcm, String language) {
        List<String> results = new CopyOnWriteArrayList<>();
        AtomicReference<SpeechUnavailableException> failure = new AtomicReference<>();
        CountDownLatch finished = new CountDownLatch(1);
        int timeout = settings.timeoutSeconds();

        try (SpeechConfig config = SpeechConfig.fromSubscription(settings.key(), settings.region())) {
            config.setSpeechRecognitionLanguage(language);
            config.setOutputFormat(OutputFormat.Detailed);
            config.requestWordLevelTimestamps();
            // An empty reference text asks the service to judge what it heard, so no script is needed.
            // Phoneme granularity returns the score of every sound of every word. IPA symbols are what a learner or a
            // teacher reads; the three best candidates for each sound tell which sound was said when it was not the right one.
            PronunciationAssessmentConfig assessment = new PronunciationAssessmentConfig("",
                    PronunciationAssessmentGradingSystem.HundredMark, PronunciationAssessmentGranularity.Phoneme, false);
            assessment.setPhonemeAlphabet("IPA");
            assessment.setNBestPhonemeCount(3);
            if ("en-US".equalsIgnoreCase(language)) assessment.enableProsodyAssessment();

            try (PushAudioInputStream stream = AudioInputStream.createPushStream(
                         AudioStreamFormat.getWaveFormatPCM(WavFormat.SAMPLE_RATE, (short) 16, (short) 1));
                 AudioConfig audio = AudioConfig.fromStreamInput(stream);
                 SpeechRecognizer recognizer = new SpeechRecognizer(config, audio)) {
                assessment.applyTo(recognizer);
                recognizer.recognized.addEventListener((sender, event) -> {
                    if (event.getResult().getReason() == ResultReason.RecognizedSpeech) {
                        results.add(event.getResult().getProperties().getProperty(PropertyId.SpeechServiceResponse_JsonResult));
                    }
                });
                recognizer.canceled.addEventListener((sender, event) -> {
                    if (event.getReason() == CancellationReason.Error) failure.set(failureOf(event.getErrorCode()));
                    finished.countDown();
                });
                recognizer.sessionStopped.addEventListener((sender, event) -> finished.countDown());

                recognizer.startContinuousRecognitionAsync().get(timeout, TimeUnit.SECONDS);
                stream.write(pcm);
                stream.close();
                if (!finished.await(timeout, TimeUnit.SECONDS)) throw new SpeechUnavailableException("SPEECH_TIMEOUT", true);
                recognizer.stopContinuousRecognitionAsync().get(timeout, TimeUnit.SECONDS);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SpeechUnavailableException("SPEECH_INTERRUPTED", true);
        } catch (TimeoutException timedOut) {
            throw new SpeechUnavailableException("SPEECH_TIMEOUT", true);
        } catch (ExecutionException | RuntimeException exception) {
            if (exception instanceof SpeechUnavailableException unavailable) throw unavailable;
            // The message of an SDK error can carry detail of the request; only its type is logged.
            log.warn("Speech analysis failed: {}", exception.getClass().getSimpleName());
            throw new SpeechUnavailableException("SPEECH_FAILED", true);
        } catch (LinkageError error) {
            // The native libraries of the SDK did not load (an image they do not run on, a missing system library).
            log.error("Speech SDK could not be loaded: {}", error.getClass().getSimpleName());
            throw new SpeechUnavailableException("SPEECH_SDK_UNAVAILABLE", true);
        }
        if (failure.get() != null) throw failure.get();
        return results;
    }

    private SpeechUnavailableException failureOf(CancellationErrorCode code) {
        log.warn("Speech analysis refused: code={}", code);
        if (code == CancellationErrorCode.TooManyRequests) return new TooManyRequestsException();
        return PERMANENT.contains(code) ? new SpeechUnavailableException("SPEECH_REJECTED_" + code.name(), false)
                : new SpeechUnavailableException("SPEECH_UNAVAILABLE_" + code.name(), true);
    }
}
