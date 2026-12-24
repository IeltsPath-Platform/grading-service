package com.ieltspath.grading.application.speaking.usecase;

import com.ieltspath.events.grading.SpeakingGradeCompletedV1;
import com.ieltspath.events.grading.SpeakingGradeRequestedV1;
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
import com.ieltspath.grading.domain.speaking.vo.SpeechSegment;
import com.ieltspath.grading.domain.speaking.vo.SpokenWord;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class GradeSpeakingUseCaseTest {
    private static final Instant NOW = Instant.parse("2026-12-24T10:00:00Z");
    private static final SpeakingGradeCompletedV1.Grade GRADE = new SpeakingGradeCompletedV1.Grade(new BigDecimal("6.0"),
            List.of(), "ok", "IELTS_SPEAKING", 1, "spk8", "checksum", Map.of(), Map.of());

    private final SpeakingGradingStore store = mock(SpeakingGradingStore.class);
    private final RecordingAnalyzer recordings = mock(RecordingAnalyzer.class);
    private final SpeakingGrader grader = mock(SpeakingGrader.class);
    private final SpeakingGradeContractMapper mapper = mock(SpeakingGradeContractMapper.class);
    private final GradingContent content = mock(GradingContent.class);
    private final GradeSpeakingUseCase useCase = new GradeSpeakingUseCase(store, recordings, grader, mapper, content,
            new SpeakingGradingPolicy(3, Duration.ofSeconds(10)), new SimpleMeterRegistry(), Clock.fixed(NOW, ZoneOffset.UTC));

    @BeforeEach
    void everythingWorks() {
        when(recordings.available()).thenReturn(true);
        when(grader.available()).thenReturn(true);
        when(recordings.analyze(any())).thenReturn(List.of(spoken()));
        when(mapper.toContract(any(), any(), anyBoolean())).thenReturn(GRADE);
        when(store.finish(any(), any())).thenReturn(true);
    }

    @Test
    void aGradeIsPublishedForTheServiceThatAsked() {
        Claim claim = claim(1);

        useCase.execute(claim);

        var result = finished(claim).data();
        assertThat(result.status()).isEqualTo(SpeakingGradeCompletedV1.GRADED);
        assertThat(result.grade()).isSameAs(GRADE);
        assertThat(result.failureCode()).isNull();
        assertThat(result.requestId()).isEqualTo(claim.requestId());
        assertThat(result.requester()).isEqualTo("learning");
        assertThat(result.subjectId()).isEqualTo(claim.request().data().subjectId());
    }

    @Test
    void withoutAModelOrASpeechServiceTheRequestFailsAtOnceAndNothingIsPaid() {
        when(grader.available()).thenReturn(false);
        Claim noModel = claim(1);
        useCase.execute(noModel);
        assertThat(finished(noModel).data().failureCode()).isEqualTo(SpeakingGradeCompletedV1.NOT_CONFIGURED);

        when(grader.available()).thenReturn(true);
        when(recordings.available()).thenReturn(false);
        Claim noSpeech = claim(1);
        useCase.execute(noSpeech);
        assertThat(finished(noSpeech).data().failureCode()).isEqualTo(SpeakingGradeCompletedV1.NOT_CONFIGURED);
        verify(recordings, never()).analyze(any());
    }

    @Test
    void silenceIsNotSentToTheModel() {
        when(recordings.analyze(any())).thenReturn(List.of(new SpeechAnalysis(List.of()), new SpeechAnalysis(List.of())));
        Claim claim = claim(1);

        useCase.execute(claim);

        assertThat(finished(claim).data().failureCode()).isEqualTo(SpeakingGradeCompletedV1.NO_SPEECH);
        verify(grader, never()).prepare(any(), any());
    }

    @Test
    void theRecordingsAreNotAnalysedWhileTheRubricCannotBeRead() {
        when(content.getActiveRubric("SPEAKING")).thenThrow(new ContentUnavailableException());
        Claim claim = claim(1);

        useCase.execute(claim);

        verify(store).retryAt(claim, SpeakingGradeCompletedV1.RUBRIC_UNAVAILABLE, NOW.plusSeconds(10));
        verify(recordings, never()).analyze(any());
    }

    @ParameterizedTest
    @MethodSource("failuresThatMayPass")
    void aFailureThatMayPassIsTriedAgainWithAGrowingDelayUntilTheLastAttempt(RuntimeException failure, String code) {
        when(recordings.analyze(any())).thenThrow(failure);

        Claim first = claim(1), second = claim(2), last = claim(3);
        useCase.execute(first);
        useCase.execute(second);
        useCase.execute(last);

        verify(store).retryAt(first, code, NOW.plusSeconds(10));
        verify(store).retryAt(second, code, NOW.plusSeconds(20));
        assertThat(finished(last).data().failureCode()).isEqualTo(code);
    }

    static Stream<Arguments> failuresThatMayPass() {
        return Stream.of(Arguments.of(new SpeechUnavailableException("SPEECH_TIMEOUT", true), "SPEECH_FAILED"),
                Arguments.of(new LlmBusyException(), "LLM_FAILED"),
                Arguments.of(new LlmUnavailableException(503), "LLM_FAILED"),
                Arguments.of(new SpeakingResultValidator.InvalidSpeakingGradeException(), "INVALID_RESULT"),
                Arguments.of(new SpeakingGradingException("INVALID_RESULT"), "INVALID_RESULT"),
                Arguments.of(new IllegalStateException("storage"), "GRADING_FAILED"));
    }

    @ParameterizedTest
    @MethodSource("failuresThatStay")
    void aFailureThatStaysEndsTheGradingOnTheFirstAttempt(RuntimeException failure, String code) {
        when(recordings.analyze(any())).thenThrow(failure);
        Claim claim = claim(1);

        useCase.execute(claim);

        assertThat(finished(claim).data().failureCode()).isEqualTo(code);
        verify(store, never()).retryAt(any(), any(), any());
    }

    static Stream<Arguments> failuresThatStay() {
        return Stream.of(Arguments.of(new SpeechUnavailableException("SPEECH_BAD_AUDIO", false), "SPEECH_FAILED"),
                Arguments.of(new SpeakingGradingException("RECORDING_UNAVAILABLE"), "RECORDING_UNAVAILABLE"),
                Arguments.of(new SpeakingPromptAssembler.TranscriptTooLongException(), "TRANSCRIPT_TOO_LONG"),
                Arguments.of(new SpeakingPromptAssembler.UnusableRubricException(), "RUBRIC_UNAVAILABLE"));
    }

    @Test
    void aGradingWhoseLastAttemptNeverEndedIsReportedAsFailed() {
        Claim claim = claim(4);

        useCase.giveUp(claim);

        var result = finished(claim).data();
        assertThat(result.status()).isEqualTo(SpeakingGradeCompletedV1.FAILED);
        assertThat(result.failureCode()).isEqualTo(SpeakingGradeCompletedV1.GRADING_FAILED);
        verifyNoInteractions(recordings);
    }

    private SpeakingGradeCompletedV1 finished(Claim claim) {
        ArgumentCaptor<SpeakingGradeCompletedV1> result = ArgumentCaptor.forClass(SpeakingGradeCompletedV1.class);
        verify(store).finish(org.mockito.ArgumentMatchers.eq(claim), result.capture());
        return result.getValue();
    }

    private static SpeechAnalysis spoken() {
        return new SpeechAnalysis(List.of(new SpeechSegment("hello", 90, 90, null, 100, 90, 0.9,
                List.of(new SpokenWord("hello", 0, 300, 90, "None")))));
    }

    private static Claim claim(int attempt) {
        return new Claim(new SpeakingGradeRequestedV1(UUID.randomUUID(), SpeakingGradeRequestedV1.EVENT_TYPE, NOW,
                "learning-service", new SpeakingGradeRequestedV1.Data("learning", UUID.randomUUID(), null, UUID.randomUUID(),
                "PART", false, List.of(new SpeakingGradeRequestedV1.Recording(1, 1, "One?", "practice/u/s/1.wav")), null,
                List.of())), attempt, null);
    }
}
