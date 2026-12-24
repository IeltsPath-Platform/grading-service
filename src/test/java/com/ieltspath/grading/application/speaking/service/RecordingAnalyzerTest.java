package com.ieltspath.grading.application.speaking.service;

import com.ieltspath.commonstorage.ObjectStorage;
import com.ieltspath.commonstorage.StorageException;
import com.ieltspath.events.grading.SpeakingGradeCompletedV1;
import com.ieltspath.events.grading.SpeakingGradeRequestedV1;
import com.ieltspath.grading.application.speaking.exception.SpeakingGradingException;
import com.ieltspath.grading.application.speaking.exception.SpeechUnavailableException;
import com.ieltspath.grading.application.speaking.port.SpeakingGradingStore;
import com.ieltspath.grading.application.speaking.port.SpeakingGradingStore.Claim;
import com.ieltspath.grading.application.speaking.port.SpeechAnalysisClient;
import com.ieltspath.grading.domain.speaking.vo.SpeechAnalysis;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RecordingAnalyzerTest {
    private static final String BUCKET = "speaking-recordings";
    private static final byte[] FIRST = {1};
    private static final byte[] SECOND = {2};
    private final SpeechAnalysis firstWords = SpeakingTestData.analysis("one", 90, 0.9);
    private final SpeechAnalysis secondWords = SpeakingTestData.analysis("two", 90, 0.9);

    private final SpeakingGradingStore store = mock(SpeakingGradingStore.class);
    private final ObjectStorage storage = mock(ObjectStorage.class);
    private final SpeechAnalysisClient speech = mock(SpeechAnalysisClient.class);
    private final RecordingAnalyzer analyzer = new RecordingAnalyzer(store, storage, speech, SpeakingSettingsFixture.defaults());
    private final Claim claim = claim();

    @BeforeEach
    void everythingWorks() {
        when(store.findAnalysis(any(), anyInt())).thenReturn(Optional.empty());
        when(storage.download(BUCKET, "speaking/u/a/1.wav")).thenReturn(FIRST);
        when(storage.download(BUCKET, "speaking/u/a/2.wav")).thenReturn(SECOND);
        when(speech.analyze(FIRST, null)).thenReturn(firstWords);
        when(speech.analyze(SECOND, null)).thenReturn(secondWords);
    }

    @Test
    void theAnalysesComeBackInTheOrderOfTheRecordingsAndEachIsStored() {
        assertThat(analyzer.analyze(claim)).containsExactly(firstWords, secondWords);

        verify(store).saveAnalysis(claim.requestId(), 0, firstWords);
        verify(store).saveAnalysis(claim.requestId(), 1, secondWords);
    }

    @Test
    void aRecordingAnEarlierAttemptAnalysedIsNotPaidForAgain() {
        when(store.findAnalysis(claim.requestId(), 0)).thenReturn(Optional.of(firstWords));

        assertThat(analyzer.analyze(claim)).containsExactly(firstWords, secondWords);

        verify(speech, never()).analyze(eq(FIRST), any());
        verify(storage, never()).download(BUCKET, "speaking/u/a/1.wav");
    }

    @Test
    void whenOneRecordingFailsTheOtherIsStillStoredForTheNextAttempt() {
        when(speech.analyze(FIRST, null)).thenThrow(new SpeechUnavailableException("SPEECH_TIMEOUT", true));

        assertThatThrownBy(() -> analyzer.analyze(claim)).isInstanceOf(SpeechUnavailableException.class);

        verify(store).saveAnalysis(claim.requestId(), 1, secondWords);
        verify(store, never()).saveAnalysis(eq(claim.requestId()), eq(0), any());
    }

    @Test
    void aRecordingIsOnlyGoneWhenTheStorageConfirmsIt() {
        var notFound = new StorageException("download", StorageException.Reason.NOT_FOUND, 404, false, "ref");
        when(storage.download(BUCKET, "speaking/u/a/1.wav")).thenThrow(notFound);

        when(storage.exists(BUCKET, "speaking/u/a/1.wav")).thenReturn(false);
        assertThatThrownBy(() -> analyzer.analyze(claim)).isInstanceOf(SpeakingGradingException.class)
                .hasMessage(SpeakingGradeCompletedV1.RECORDING_UNAVAILABLE);

        when(storage.exists(BUCKET, "speaking/u/a/1.wav")).thenReturn(true);
        assertThatThrownBy(() -> analyzer.analyze(claim)).isSameAs(notFound);
    }

    private static Claim claim() {
        UUID attempt = UUID.randomUUID();
        return new Claim(new SpeakingGradeRequestedV1(UUID.randomUUID(), SpeakingGradeRequestedV1.EVENT_TYPE, Instant.now(),
                "assessment-service", new SpeakingGradeRequestedV1.Data("assessment", attempt, attempt, UUID.randomUUID(),
                "PART", true, List.of(new SpeakingGradeRequestedV1.Recording(1, 1, "One?", "speaking/u/a/1.wav"),
                new SpeakingGradeRequestedV1.Recording(1, 2, "Two?", "speaking/u/a/2.wav")), null, List.of())), 1, null);
    }
}
