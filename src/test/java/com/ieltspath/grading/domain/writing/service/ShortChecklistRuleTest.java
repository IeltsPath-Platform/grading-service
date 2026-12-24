package com.ieltspath.grading.domain.writing.service;

import com.ieltspath.grading.domain.writing.service.ShortChecklistRule.Raw;
import com.ieltspath.grading.domain.writing.vo.WritingGrade;
import com.ieltspath.grading.domain.writing.vo.WritingGrade.ChecklistJudgment;
import com.ieltspath.grading.domain.writing.vo.WritingGrade.Judgment;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The rules of short writing that come before the general judgment rules, and the grouping by knowledge point. */
class ShortChecklistRuleTest {
    private static final UUID POINT_A = UUID.randomUUID();
    private static final UUID POINT_B = UUID.randomUUID();
    private static final List<String> GIVEN = java.util.Arrays.asList("Describe the chart.", "Facts:   Tea 40", null);

    private final ShortChecklistRule rule = new ShortChecklistRule();

    private static Raw raw(String judgment, String excerpt) {
        return new Raw("X", judgment, excerpt, "reason", "fix");
    }

    private Raw sanitized(String judgment, String excerpt) {
        return rule.sanitize(List.of(raw(judgment, excerpt)), GIVEN).getFirst();
    }

    private static ChecklistJudgment item(UUID point, Judgment judgment) {
        return new ChecklistJudgment("C", point, judgment, judgment == Judgment.NOT_ASSESSED ? null : "words here ok",
                judgment == Judgment.NOT_ASSESSED ? null : "why", null);
    }

    @Test
    void aPassNeedsAtLeastThreeWordsOfItsOwn() {
        assertEquals("PASS", sanitized("PASS", "sales rose sharply").judgment());
        assertEquals("NOT_ASSESSED", sanitized("PASS", "sales rose").judgment());
        assertEquals("NOT_ASSESSED", sanitized(" pass ", "sales").judgment());
    }

    @Test
    void aFailMayQuoteFewerThanThreeWords() {
        assertEquals("FAIL", sanitized("FAIL", "sales rose").judgment());
    }

    @Test
    void aPassQuotingWhatTheLearnerWasGivenIsNotAssessedWhateverTheCaseOrSpacing() {
        assertEquals("NOT_ASSESSED", sanitized("PASS", "DESCRIBE THE chart.").judgment());
        assertEquals("NOT_ASSESSED", sanitized("PASS", "Facts: Tea 40").judgment(), "white space is collapsed");
        assertEquals("NOT_ASSESSED", sanitized("PASS", "describe the chart").judgment(), "punctuation may differ at the end");
    }

    @Test
    void aFailIsNeverDowngradedForQuotingTheTask() {
        assertEquals("FAIL", sanitized("FAIL", "tea 40").judgment());
        assertEquals("FAIL", sanitized("FAIL", "Describe the chart.").judgment());
    }

    @Test
    void theGivenTextIsMatchedOnWholeWordsNotOnLetters() {
        List<String> given = List.of("she goes to school every day");

        assertEquals("PASS", rule.sanitize(List.of(raw("PASS", "he go to school")), given).getFirst().judgment());
        assertEquals("PASS", rule.sanitize(List.of(raw("PASS", "goes to scho")), given).getFirst().judgment());
        assertEquals("NOT_ASSESSED", rule.sanitize(List.of(raw("PASS", "goes to school every")), given).getFirst()
                .judgment());
    }

    @Test
    void aBreakingJudgmentLosesItsQuotationReasonAndFix() {
        Raw result = sanitized("PASS", "Describe the chart.");

        assertEquals("NOT_ASSESSED", result.judgment());
        assertNull(result.excerpt());
        assertNull(result.reason());
        assertNull(result.fix());
        assertEquals("X", result.code());
    }

    @Test
    void otherAnswersPassThroughAsTheyAre() {
        Raw notAssessed = raw("NOT_ASSESSED", "");
        Raw unknown = raw("MAYBE", "sales rose sharply");
        Raw noExcerpt = raw("PASS", null);

        assertEquals(List.of(notAssessed, unknown, noExcerpt), rule.sanitize(List.of(notAssessed, unknown, noExcerpt), GIVEN));
        assertEquals(List.of(), rule.sanitize(java.util.Arrays.asList((Raw) null), GIVEN));
    }

    @Test
    void aPointPassesWhenEveryRequiredItemPassesAndFailsOnAnyFail() {
        var points = rule.byKnowledgePoint(List.of(item(POINT_A, Judgment.PASS), item(POINT_A, Judgment.PASS),
                item(POINT_B, Judgment.PASS), item(POINT_B, Judgment.FAIL)), Map.of());

        assertEquals(List.of(POINT_A, POINT_B), points.stream().map(WritingGrade.KnowledgeJudgment::knowledgePointId).toList());
        assertEquals(Judgment.PASS, points.get(0).judgment());
        assertEquals(Judgment.FAIL, points.get(1).judgment());
    }

    @Test
    void aRequiredItemThatWasNotAssessedLeavesThePointNotAssessed() {
        var points = rule.byKnowledgePoint(List.of(item(POINT_A, Judgment.PASS), item(POINT_A, Judgment.NOT_ASSESSED)),
                Map.of());

        assertEquals(Judgment.NOT_ASSESSED, points.getFirst().judgment());
    }

    @Test
    void optionalItemsDoNotDecideThePoint() {
        var points = rule.byKnowledgePoint(List.of(item(POINT_A, Judgment.PASS), optional(POINT_A, Judgment.FAIL),
                optional(POINT_A, Judgment.NOT_ASSESSED)), Map.of());

        assertEquals(Judgment.PASS, points.getFirst().judgment());
    }

    private static ChecklistJudgment optional(UUID point, Judgment judgment) {
        ChecklistJudgment item = item(point, judgment);
        return new ChecklistJudgment(item.code(), point, judgment, item.excerpt(), item.reason(), null, false);
    }

    @Test
    void aPointWithNoAssessedItemIsNotAssessedAndCarriesNoQuotation() {
        var points = rule.byKnowledgePoint(List.of(item(POINT_A, Judgment.NOT_ASSESSED)), Map.of());

        assertEquals(Judgment.NOT_ASSESSED, points.getFirst().judgment());
        assertNull(points.getFirst().excerpt());
        assertNull(points.getFirst().reason());
    }

    @Test
    void itemsWithoutAPointBelongToNoPointAndLabelsNameThePoints() {
        var points = rule.byKnowledgePoint(List.of(item(null, Judgment.PASS), item(POINT_A, Judgment.PASS)),
                Map.of(POINT_A, new ShortChecklistRule.Label("W_A", "Point A")));

        assertEquals(1, points.size());
        assertEquals("W_A", points.getFirst().code());
        assertEquals("Point A", points.getFirst().name());
    }

    @Test
    void theFixIsTrimmedCappedAndEmptyWhenBlank() {
        assertNull(ShortChecklistRule.fix(null));
        assertNull(ShortChecklistRule.fix("  "));
        assertEquals("Do this.", ShortChecklistRule.fix("  Do this. "));
        assertEquals(ShortChecklistRule.MAX_FIX_CHARS, ShortChecklistRule.fix("x".repeat(500)).length());
    }
}
