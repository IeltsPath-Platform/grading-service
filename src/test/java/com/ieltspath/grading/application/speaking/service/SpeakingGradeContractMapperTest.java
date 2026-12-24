package com.ieltspath.grading.application.speaking.service;

import com.ieltspath.events.grading.SpeakingGradeCompletedV1;
import com.ieltspath.events.grading.SpeakingGradeRequestedV1;
import com.ieltspath.grading.application.speaking.exception.SpeakingGradingException;
import com.ieltspath.grading.domain.speaking.vo.SpeakingScope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SpeakingGradeContractMapperTest {
    private final SpeakingGradeContractMapper mapper = new SpeakingGradeContractMapper(SpeakingSettingsFixture.defaults());
    private final SpeakingPromptAssembler.Prepared prepared =
            new SpeakingPromptAssembler.Prepared(SpeakingTestData.rubric(), "checksum", "prompt");

    @Test
    void theRequestBecomesTheGradersInput() {
        UUID point = UUID.randomUUID();
        var data = new SpeakingGradeRequestedV1.Data("learning", UUID.randomUUID(), null, UUID.randomUUID(), "FULL", false,
                List.of(new SpeakingGradeRequestedV1.Recording(1, 1, "First?", "a/b/c"),
                        new SpeakingGradeRequestedV1.Recording(2, 1, "Second?", "a/b/d")),
                new SpeakingGradeRequestedV1.Learner(
                        List.of(new SpeakingGradeRequestedV1.KnowledgePoint(point, "S60", null)),
                        List.of(new SpeakingGradeRequestedV1.History(point, "S60", "speaking", "PRIORITY", "steady",
                                List.of(new SpeakingGradeRequestedV1.ErrorCount("SPK_X", 2)), true))),
                List.of(new SpeakingGradeRequestedV1.ErrorType("SPK_X", "X")));
        var first = SpeakingTestData.analysis("one two three", 90, 0.9);
        var second = SpeakingTestData.analysis("four five", 80, 0.9);

        var input = mapper.toInput(data, List.of(first, second));

        assertThat(input.scope()).isEqualTo(SpeakingScope.FULL);
        assertThat(input.answers()).extracting(SpeakingGradingInput.Answer::questionText).containsExactly("First?", "Second?");
        assertThat(input.answers()).extracting(SpeakingGradingInput.Answer::analysis).containsExactly(first, second);
        assertThat(input.learner().catalog()).containsExactly(new LearnerContext.CatalogPoint(point, "S60", ""));
        assertThat(input.learner().history()).containsExactly(new LearnerContext.HistoryLine(point, "S60", "speaking", true,
                "steady", List.of(new LearnerContext.ErrorCount("SPK_X", 2)), true));
        assertThat(input.errorCodes()).containsExactly(new SpeakingGradingInput.ErrorOption("SPK_X", "X"));
    }

    @Test
    void theBandOfAWholeTestIsKeptAndTheStoredLayersGoAlongUnchanged() {
        var grade = mapper.toContract(assembled(new BigDecimal("6.5"), "6.0", "7.0", "6.0", "7.0"), prepared, true);

        assertThat(grade.overallBand()).isEqualByComparingTo("6.5");
        assertThat(grade.criteria()).extracting(SpeakingGradeCompletedV1.Criterion::code).containsExactly("FC", "LR", "GRA", "PR");
        assertThat(grade.summary()).isEqualTo("Good.");
        assertThat(grade.rubricCode()).isEqualTo("IELTS_SPEAKING");
        assertThat(grade.promptVersion()).isEqualTo(SpeakingPromptAssembler.PROMPT_VERSION);
        assertThat(grade.promptChecksum()).isEqualTo("checksum");
        assertThat(grade.signals()).containsEntry("usableAsEvidence", true);
    }

    @ParameterizedTest
    @CsvSource({"6.0,6.0,6.0,7.0,6.5", "6.0,6.0,7.0,7.0,6.5", "6.0,7.0,7.0,7.0,7.0", "5.5,5.5,5.5,6.0,5.5"})
    void aTestWithoutAnOverallBandGetsTheMeanOfItsCriteriaToTheNearestHalf(String fc, String lr, String gra, String pr,
                                                                           String expected) {
        var grade = mapper.toContract(assembled(null, fc, lr, gra, pr), prepared, true);

        assertThat(grade.overallBand()).isEqualByComparingTo(expected);
        assertThat((BigDecimal) grade.display().get("overallBand")).isEqualByComparingTo(expected);
    }

    @Test
    void practiceOfOnePartStaysWithoutAnOverallBand() {
        var grade = mapper.toContract(assembled(null, "6.0", "6.0", "6.0", "6.0"), prepared, false);

        assertThat(grade.overallBand()).isNull();
        assertThat(grade.display()).doesNotContainKey("overallBand");
    }

    @Test
    void aMissingCriterionIsNoGradeWhenTheBandIsNeeded() {
        assertThatThrownBy(() -> mapper.toContract(assembled(null, "6.0", "6.0", "6.0"), prepared, true))
                .isInstanceOf(SpeakingGradingException.class).hasMessage(SpeakingGradeCompletedV1.INVALID_RESULT);
    }

    @Test
    void theAssemblersOwnResultIsReadable() {
        var input = SpeakingTestData.input(SpeakingScope.PART, new int[]{1},
                SpeakingTestData.analysis(SpeakingTestData.SENTENCE, 90, 0.95));
        var valid = new SpeakingResultValidator(new com.fasterxml.jackson.databind.ObjectMapper())
                .validate(SpeakingTestData.goodAnswer("6", "6", "6"), input, java.util.Set.of(), false);
        var real = new SpeakingResultAssembler(SpeakingSettingsFixture.defaults()).assemble(SpeakingTestData.rubric(), input, valid);

        var grade = mapper.toContract(real, prepared, true);

        assertThat(grade.criteria()).hasSize(4);
        assertThat(grade.overallBand()).isNotNull();
        assertThat(grade.display()).containsKeys("criteria", "transcripts", "overallBand");
        assertThat(grade.signals()).isNotEmpty();
    }

    private static SpeakingResultAssembler.Assembled assembled(BigDecimal overall, String... bands) {
        List<Map<String, Object>> criteria = new ArrayList<>();
        List<String> codes = List.of("FC", "LR", "GRA", "PR");
        for (int index = 0; index < bands.length; index++) {
            criteria.add(Map.of("code", codes.get(index), "band", new BigDecimal(bands[index]), "comment", "ok"));
        }
        return new SpeakingResultAssembler.Assembled(Map.of("display", Map.of("criteria", criteria, "summary", "Good."),
                "signals", Map.of("usableAsEvidence", true)), overall);
    }
}
