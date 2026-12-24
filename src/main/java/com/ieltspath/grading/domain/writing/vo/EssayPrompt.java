package com.ieltspath.grading.domain.writing.vo;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * What an essay is graded against, frozen with the submission so a resend never reads Content again.
 * {@code chartFacts} (Task 1) and {@code sampleAnswer} never reach the learner before the rules allow it.
 * {@code images} is empty for a prompt stored before images were kept with it, or for a task without a chart.
 * {@code questionId} is the question every version of the prompt belongs to: it is what tells "the same prompt again"
 * from a different one. It is null for a prompt stored before it was kept, and for a library prompt of free writing.
 * A short writing prompt ({@code task} SHORT) has no pass band: it carries its own word range ({@code minWords},
 * {@code maxWords}), a {@code format} and the {@code checklist} its answer is judged against; those are empty for
 * every other task and for a prompt stored before short writing existed.
 */
public record EssayPrompt(UUID questionVersionId, String stem, String task, Integer minWords, BigDecimal passBand,
                          String chartFacts, String sampleAnswer, List<Image> images,
                          List<UUID> knowledgePointIds, UUID questionId, String format, Integer maxWords,
                          List<ChecklistItem> checklist) {
    /** The task value of a short writing prompt. */
    public static final String SHORT = "SHORT";

    public EssayPrompt {
        images = images == null ? List.of() : images;
        checklist = checklist == null ? List.of() : List.copyOf(checklist);
    }

    public EssayPrompt(UUID questionVersionId, String stem, String task, Integer minWords, BigDecimal passBand,
                       String chartFacts, String sampleAnswer, List<Image> images, List<UUID> knowledgePointIds,
                       UUID questionId) {
        this(questionVersionId, stem, task, minWords, passBand, chartFacts, sampleAnswer, images, knowledgePointIds,
                questionId, null, null, List.of());
    }

    public EssayPrompt(UUID questionVersionId, String stem, String task, Integer minWords, BigDecimal passBand,
                       String chartFacts, String sampleAnswer, List<Image> images, List<UUID> knowledgePointIds) {
        this(questionVersionId, stem, task, minWords, passBand, chartFacts, sampleAnswer, images, knowledgePointIds,
                null);
    }

    /**
     * Whether this is a short writing prompt. Not named {@code isShort}: Jackson would store it as a property of the
     * frozen prompt.
     */
    public boolean shortPrompt() {
        return SHORT.equals(task);
    }

    /**
     * The checklist of a short writing answer spec as Content sends it. An entry without a code or a criterion is
     * dropped, and so is a repeated code; an item whose knowledge point id is missing or unreadable is kept without one,
     * so it is judged but moves no mastery.
     */
    public static List<ChecklistItem> checklistOf(Object raw) {
        if (!(raw instanceof List<?> entries)) return List.of();
        List<ChecklistItem> items = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Object entry : entries) {
            if (!(entry instanceof Map<?, ?> item)) continue;
            if (!(item.get("code") instanceof String code) || code.isBlank() || !seen.add(code)) continue;
            if (!(item.get("criterion") instanceof String criterion) || criterion.isBlank()) continue;
            items.add(new ChecklistItem(code, uuid(item.get("knowledgePointId")), criterion,
                    !Boolean.FALSE.equals(item.get("required"))));
        }
        return List.copyOf(items);
    }

    private static UUID uuid(Object value) {
        if (!(value instanceof String text)) return null;
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException unreadable) {
            return null;
        }
    }

    public record Image(String mediaUrl, String altText) {}

    /**
     * One thing a short answer must do. {@code knowledgePointId} is the point the item is evidence for; null when the
     * item's point could not be resolved. A {@code required} item decides whether the answer passes and what its point
     * gets; an optional one is only commented on. An item stored without the flag is required.
     */
    public record ChecklistItem(String code, UUID knowledgePointId, String criterion, Boolean required) {
        public ChecklistItem {
            required = required == null || required;
        }

        public ChecklistItem(String code, UUID knowledgePointId, String criterion) {
            this(code, knowledgePointId, criterion, null);
        }
    }
}
