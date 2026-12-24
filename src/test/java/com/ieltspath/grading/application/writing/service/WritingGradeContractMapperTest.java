package com.ieltspath.grading.application.writing.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.ieltspath.events.grading.WritingGradingRequestedV1;
import com.ieltspath.grading.domain.writing.vo.WritingGrade;
import com.ieltspath.grading.domain.writing.vo.WritingGrade.Judgment;
import org.junit.jupiter.api.Test;

import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** No part of a grade may be lost between this service's model and the published contract. */
class WritingGradeContractMapperTest {
    private final ObjectMapper json = new ObjectMapper();
    private final WritingGradeContractMapper mapper = new WritingGradeContractMapper(json);

    @Test
    void everyFieldOfAGradeSurvivesTheTripThroughTheContract() throws Exception {
        WritingGrade grade = fullGrade();
        assertNoNullField(grade);

        var contract = mapper.toContract(grade);

        var back = json.copy().setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .readValue(json.writeValueAsBytes(contract), WritingGrade.class);
        assertEquals(grade, back);
    }

    @Test
    void aShortGradeHasNoCriteriaAndNoBand() {
        var contract = mapper.toContract(new WritingGrade(List.of(), List.of(), null, null)
                .withChecklist(List.of(new WritingGrade.ChecklistJudgment("GREETING", null, Judgment.PASS, "Dear", null,
                        null)), "Dear Anna"));

        assertEquals("PASS", contract.checklist().getFirst().judgment());
        assertEquals(null, contract.overallBand());
        assertEquals("Dear Anna", contract.rewrite());
    }

    @Test
    void thePromptKeepsWhatTheGraderReads() {
        UUID point = UUID.randomUUID(), version = UUID.randomUUID();
        var prompt = mapper.toPrompt(new WritingGradingRequestedV1.Prompt(version, "stem", "SHORT", 40, 80,
                new BigDecimal("6.5"), "facts", List.of(point), "EMAIL",
                List.of(new WritingGradingRequestedV1.ChecklistItem("GREETING", point, "Greets", false))));

        assertEquals(version, prompt.questionVersionId());
        assertEquals("stem", prompt.stem());
        assertEquals("SHORT", prompt.task());
        assertEquals(40, prompt.minWords());
        assertEquals(80, prompt.maxWords());
        assertEquals(new BigDecimal("6.5"), prompt.passBand());
        assertEquals("facts", prompt.chartFacts());
        assertEquals(List.of(point), prompt.knowledgePointIds());
        assertEquals("EMAIL", prompt.format());
        assertEquals("GREETING", prompt.checklist().getFirst().code());
        assertEquals(false, prompt.checklist().getFirst().required());
    }

    private static void assertNoNullField(Record value) throws Exception {
        for (RecordComponent component : value.getClass().getRecordComponents()) {
            assertNotNull(component.getAccessor().invoke(value), "set " + component.getName() + " in the sample grade");
        }
    }

    private static WritingGrade fullGrade() {
        UUID point = UUID.randomUUID();
        BigDecimal band = new BigDecimal("6.5");
        var judgment = new WritingGrade.KnowledgeJudgment(point, "KP", "Point", Judgment.NOT_ASSESSED, "quote", "why");
        return new WritingGrade(
                List.of(new WritingGrade.Criterion("TA", band, List.of("s"), List.of("i"), point, List.of(judgment),
                        List.of("quote"), "descriptor", new WritingGrade.NextBand(new BigDecimal("7.0"), "next"))),
                List.of(new WritingGrade.Correction("goed", "went", "GRAMMAR", "TENSE", "Tense", "hint", 2, point, "KP",
                        "why", WritingGrade.Correction.ERROR, true)),
                "summary", band,
                List.of(new WritingGrade.StudyPoint("AI", "TA", band, point, "KP", "Point", "title", "why", "quote", point)),
                "v3", "model",
                List.of(new WritingGrade.AppliedBandLimit("TOO_SHORT", "TA", new BigDecimal("5.0"), band, "message")),
                List.of(new WritingGrade.Priority("title", "why", List.of("quote"), "do", List.of("TENSE"))),
                List.of(new WritingGrade.ErrorExample("TENSE", "wrong", "right")),
                new WritingGrade.Task1Checks(List.of(new WritingGrade.DataCheck("quote", "WRONG", "5")), 1, true, false,
                        false, "opinion"),
                new WritingGrade.Task2Checks(List.of(new WritingGrade.QuestionPart("part", "FULL", "quote")),
                        new WritingGrade.Position(true, true, "quote", false, "conflict"),
                        List.of(new WritingGrade.OutlineItem("BODY", "idea", true, "quote"))),
                List.of(judgment),
                List.of(new WritingGrade.ChecklistJudgment("GREETING", point, Judgment.FAIL, "quote", "why", "fix", false)),
                "rewrite");
    }
}
