package com.ieltspath.grading.domain.writing.service;

import com.ieltspath.grading.domain.writing.vo.WritingGrade;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The rules that belong to short writing alone. A short answer is easy to game, so before the general judgment rules
 * run (the quotation is exact text of the answer; a correction contradicts a PASS) the model's answers are held to two
 * more, both about a PASS (a FAIL is never downgraded): it must quote at least {@link #MIN_PASS_WORDS} words, and its
 * quotation may not be text the learner was given in the prompt, the checklist or the chart facts (matched as whole
 * words, ignoring case and spacing). The items are then grouped by knowledge point, which is the level at
 * which mastery evidence is kept.
 */
public final class ShortChecklistRule {
    public static final int MIN_PASS_WORDS = 3;
    public static final int MAX_FIX_CHARS = 300;

    /** What the model said about one checklist item, as parsed from its reply and not yet trusted. */
    public record Raw(String code, String judgment, String excerpt, String reason, String fix) {}

    /** How a knowledge point is shown on a grade. */
    public record Label(String code, String name) {}

    /**
     * The same answers where a judgment that breaks a short writing rule is changed to NOT_ASSESSED, with its quotation
     * and reason dropped. {@code givenTexts} are the prompt, checklist and chart facts.
     */
    public List<Raw> sanitize(List<Raw> raws, List<String> givenTexts) {
        List<String> given = givenTexts.stream().filter(Objects::nonNull).map(ShortChecklistRule::normalized).toList();
        List<Raw> result = new ArrayList<>(raws.size());
        for (Raw raw : raws) {
            if (raw == null) continue;
            result.add(breaksOwnRules(raw, given) ? new Raw(raw.code(), "NOT_ASSESSED", null, null, null) : raw);
        }
        return List.copyOf(result);
    }

    private static boolean breaksOwnRules(Raw raw, List<String> given) {
        String judgment = raw.judgment() == null ? "" : raw.judgment().trim().toUpperCase(Locale.ROOT);
        if (!judgment.equals("PASS") && !judgment.equals("FAIL")) return false;
        String excerpt = raw.excerpt() == null ? "" : raw.excerpt().trim();
        if (excerpt.isEmpty()) return false;
        // Both rules protect a PASS, which is what a learner gains by copying; a FAIL only costs, so it is never downgraded.
        if (!judgment.equals("PASS")) return false;
        if (WritingScore.countWords(excerpt) < MIN_PASS_WORDS) return true;
        Pattern asWholeWords = Pattern.compile("(?<![\\p{L}\\p{N}])" + Pattern.quote(normalized(excerpt))
                + "(?![\\p{L}\\p{N}])");
        for (String text : given) {
            if (asWholeWords.matcher(text).find()) return true;
        }
        return false;
    }

    /**
     * One judgment per knowledge point of the checklist, in the order the points first appear, decided by the point's
     * required items alone. Any of them FAIL gives FAIL; all of them PASS gives PASS; anything else gives NOT_ASSESSED,
     * which is no evidence. Items without a knowledge point belong to no point.
     */
    public List<WritingGrade.KnowledgeJudgment> byKnowledgePoint(List<WritingGrade.ChecklistJudgment> items,
                                                                  Map<UUID, Label> labels) {
        Map<UUID, List<WritingGrade.ChecklistJudgment>> grouped = new LinkedHashMap<>();
        for (WritingGrade.ChecklistJudgment item : items) {
            if (item.knowledgePointId() != null) {
                grouped.computeIfAbsent(item.knowledgePointId(), ignored -> new ArrayList<>()).add(item);
            }
        }
        List<WritingGrade.KnowledgeJudgment> judgments = new ArrayList<>();
        for (Map.Entry<UUID, List<WritingGrade.ChecklistJudgment>> point : grouped.entrySet()) {
            List<WritingGrade.ChecklistJudgment> required = point.getValue().stream()
                    .filter(WritingGrade.ChecklistJudgment::required).toList();
            WritingGrade.ChecklistJudgment failed = required.stream()
                    .filter(item -> item.judgment() == WritingGrade.Judgment.FAIL).findFirst().orElse(null);
            boolean allPassed = !required.isEmpty()
                    && required.stream().allMatch(item -> item.judgment() == WritingGrade.Judgment.PASS);
            WritingGrade.ChecklistJudgment shown = failed != null ? failed : allPassed ? required.getFirst() : null;
            Label label = labels.get(point.getKey());
            judgments.add(new WritingGrade.KnowledgeJudgment(point.getKey(), label == null ? null : label.code(),
                    label == null ? null : label.name(),
                    shown == null ? WritingGrade.Judgment.NOT_ASSESSED : shown.judgment(),
                    shown == null ? null : shown.excerpt(), shown == null ? null : shown.reason()));
        }
        return List.copyOf(judgments);
    }

    /**
     * Whether the model failed an item for something the answer left out altogether. There is nothing to quote then, so
     * the FAIL stands on its reason. A quotation that was given but is not in the answer does not count.
     */
    public static boolean failedAsMissing(Raw raw) {
        return raw != null && raw.judgment() != null && raw.judgment().trim().equalsIgnoreCase("FAIL")
                && (raw.excerpt() == null || raw.excerpt().isBlank())
                && raw.reason() != null && !raw.reason().isBlank();
    }

    /** The model's way to fix a failed item, trimmed and capped; null when it gave none. */
    public static String fix(String value) {
        if (value == null || value.isBlank()) return null;
        String trimmed = value.trim();
        return trimmed.length() <= MAX_FIX_CHARS ? trimmed : trimmed.substring(0, MAX_FIX_CHARS);
    }

    /** Lower case, with every run of white space as one space, so a copied phrase is found despite its spacing. */
    static String normalized(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    }
}
