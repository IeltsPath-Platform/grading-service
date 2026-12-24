package com.ieltspath.grading.application.writing.usecase;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ieltspath.events.grading.WritingGradingCompletedV1;
import com.ieltspath.events.grading.WritingGradingRequestedV1;
import com.ieltspath.grading.application.shared.exception.LlmBusyException;
import com.ieltspath.grading.application.shared.port.PremiumLookup;
import com.ieltspath.grading.application.writing.exception.WritingGradingException;
import com.ieltspath.grading.application.writing.port.WritingGradingStore;
import com.ieltspath.grading.application.writing.port.WritingGradingStore.Claim;
import com.ieltspath.grading.application.writing.service.EssayGrader;
import com.ieltspath.grading.application.writing.service.WritingGradeContractMapper;
import com.ieltspath.grading.application.writing.service.WritingGradingPolicy;
import com.ieltspath.grading.domain.writing.vo.WritingGrade;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GradeWritingUseCaseTest {
    /** 17:30 UTC is already the next day in Vietnam. */
    private static final Instant NOW = Instant.parse("2026-12-24T17:30:00Z");
    private static final LocalDate VIETNAM_DAY = LocalDate.of(2026, 12, 25);

    private final WritingGradingStore store = mock(WritingGradingStore.class);
    private final EssayGrader grader = mock(EssayGrader.class);
    private final PremiumLookup premium = mock(PremiumLookup.class);
    private final WritingGradingPolicy policy = new WritingGradingPolicy(4, Duration.ofSeconds(30), 20, 40,
            ZoneId.of("Asia/Ho_Chi_Minh"));
    private final GradeWritingUseCase useCase = new GradeWritingUseCase(store, grader,
            new WritingGradeContractMapper(new ObjectMapper()), premium, policy, new SimpleMeterRegistry(),
            Clock.fixed(NOW, ZoneOffset.UTC));

    @BeforeEach
    void theGraderWorks() {
        when(grader.available()).thenReturn(true);
        when(grader.grade(any(), any())).thenReturn(new EssayGrader.GradedEssay(
                new WritingGrade(List.of(), List.of(), "ok", new BigDecimal("6.0")), "IELTS@2+tplv3"));
        when(store.useDailyAllowance(any(), any(), anyInt())).thenReturn(true);
        when(store.finish(any(), any())).thenReturn(true);
    }

    @Test
    void aGradedEssayIsPublishedForTheServiceThatAsked() {
        Claim claim = claim(1, false, null);

        useCase.execute(claim);

        var result = finished(claim).data();
        assertEquals(claim.requestId(), result.requestId());
        assertEquals("learning", result.requester());
        assertEquals(claim.request().data().subjectId(), result.subjectId());
        assertEquals(claim.request().data().groupId(), result.groupId());
        assertEquals(WritingGradingCompletedV1.GRADED, result.status());
        assertEquals("IELTS@2+tplv3", result.promptVersion());
        assertEquals(new BigDecimal("6.0"), result.grade().overallBand());
        assertNull(result.failureCode());
        verify(store, never()).useDailyAllowance(any(), any(), anyInt());
    }

    @ParameterizedTest
    @CsvSource({"false, 20", "true, 40"})
    void theAllowanceIsTakenOnTheLearnersDayBeforeTheModelIsCalled(boolean hasPremium, int limit) {
        Claim claim = claim(1, true, null);
        when(premium.premium(claim.request().data().userId())).thenReturn(hasPremium);

        useCase.execute(claim);

        verify(store).useDailyAllowance(claim, VIETNAM_DAY, limit);
    }

    @Test
    void aGradingTriedAgainDoesNotTakeASecondUnit() {
        useCase.execute(claim(2, true, VIETNAM_DAY));

        verify(store, never()).useDailyAllowance(any(), any(), anyInt());
        verify(grader).grade(any(), any());
    }

    @Test
    void withNoAllowanceLeftTheRequesterIsToldAtOnceAndTheModelIsNotCalled() {
        when(store.useDailyAllowance(any(), any(), anyInt())).thenReturn(false);
        Claim claim = claim(1, true, null);

        useCase.execute(claim);

        assertFailed(claim, "DAILY_LIMIT_REACHED");
        verify(grader, never()).grade(any(), any());
    }

    @ParameterizedTest
    @CsvSource({"1, 30", "2, 60", "3, 120"})
    void aFailureThatMayPassIsTriedAgainLaterEachTime(int attempt, long seconds) {
        when(grader.grade(any(), any())).thenThrow(new WritingGradingException("LLM_UNAVAILABLE"));
        Claim claim = claim(attempt, false, null);

        useCase.execute(claim);

        verify(store).retryAt(claim, "LLM_UNAVAILABLE", NOW.plusSeconds(seconds));
        verify(store, never()).finish(any(), any());
    }

    @Test
    void theLastAttemptEndsTheGradingAsFailed() {
        when(grader.grade(any(), any())).thenThrow(new WritingGradingException("INVALID_GRADE"));
        Claim claim = claim(4, false, null);

        useCase.execute(claim);

        assertFailed(claim, "INVALID_GRADE");
        verify(store, never()).retryAt(any(), any(), any());
    }

    @Test
    void anInvalidPromptIsNeverTriedAgain() {
        when(grader.grade(any(), any())).thenThrow(new WritingGradingException("INVALID_PROMPT"));
        Claim claim = claim(1, false, null);

        useCase.execute(claim);

        assertFailed(claim, "INVALID_PROMPT");
    }

    @Test
    void aBusyModelAndAnUnexpectedErrorAreTriedAgainToo() {
        when(grader.grade(any(), any())).thenThrow(new LlmBusyException()).thenThrow(new IllegalStateException("bug"));
        Claim claim = claim(1, false, null);

        useCase.execute(claim);
        useCase.execute(claim);

        verify(store).retryAt(eq(claim), eq("LLM_BUSY"), any());
        verify(store).retryAt(eq(claim), eq("GRADING_FAILED"), any());
    }

    @Test
    void withoutAConfiguredModelTheRequesterIsToldAtOnceAndNoAllowanceIsUsed() {
        when(grader.available()).thenReturn(false);
        Claim claim = claim(1, true, null);

        useCase.execute(claim);

        assertFailed(claim, "NOT_CONFIGURED");
        verify(store, never()).useDailyAllowance(any(), any(), anyInt());
    }

    @Test
    void anAbandonedGradingStillGivesTheRequesterAResult() {
        Claim claim = claim(5, false, null);

        useCase.giveUp(claim);

        assertFailed(claim, "GRADING_ABANDONED");
    }

    private WritingGradingCompletedV1 finished(Claim claim) {
        var result = ArgumentCaptor.forClass(WritingGradingCompletedV1.class);
        verify(store).finish(eq(claim), result.capture());
        assertNotNull(result.getValue().eventId());
        assertEquals(NOW, result.getValue().occurredAt());
        return result.getValue();
    }

    private void assertFailed(Claim claim, String code) {
        var result = finished(claim).data();
        assertEquals(WritingGradingCompletedV1.FAILED, result.status());
        assertEquals(code, result.failureCode());
        assertNull(result.grade());
        assertNull(result.promptVersion());
    }

    private static Claim claim(int attempt, boolean counts, LocalDate quotaDay) {
        return new Claim(new WritingGradingRequestedV1(UUID.randomUUID(), WritingGradingRequestedV1.EVENT_TYPE, NOW,
                "learning-service", new WritingGradingRequestedV1.Data("learning", UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), counts, new WritingGradingRequestedV1.Prompt(UUID.randomUUID(), "stem", "TASK_2", 250,
                null, new BigDecimal("6.0"), null, null, null, null), "essay")), attempt, quotaDay, null);
    }
}
