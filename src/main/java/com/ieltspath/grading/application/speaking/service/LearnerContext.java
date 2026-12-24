package com.ieltspath.grading.application.speaking.service;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * What the grader may be told about the learner's own Speaking standing, so the advice fits them. It is deliberately poor
 * in numbers: a level in words, a trend in words and the error codes seen lately. A mastery figure or an earlier band
 * would make the model anchor its band on the past.
 *
 * @param catalog the Speaking points the grader may name
 * @param history the weak ones among them for this learner
 */
public record LearnerContext(List<CatalogPoint> catalog, List<HistoryLine> history) {
    /** A Speaking knowledge point the grader may name, with what the learner can do once they have it. */
    public record CatalogPoint(UUID id, String code, String canDo) { }

    public record ErrorCount(String code, int count) { }

    /** {@code source} is {@code speaking} or {@code from writing}; {@code trend} is null when too few answers to tell. */
    public record HistoryLine(UUID id, String code, String source, boolean priority, String trend,
                              List<ErrorCount> recentErrors, boolean reviewPending) {
        public HistoryLine {
            recentErrors = List.copyOf(recentErrors);
        }

        public String level() {
            return priority ? "priority" : "needs consolidation";
        }
    }

    public LearnerContext {
        catalog = List.copyOf(catalog);
        history = List.copyOf(history);
    }

    public static LearnerContext empty() {
        return new LearnerContext(List.of(), List.of());
    }

    /** The id of every point the grader may name, by its code. */
    public Map<String, UUID> idsByCode() {
        Map<String, UUID> ids = new HashMap<>();
        catalog.forEach(point -> ids.put(point.code(), point.id()));
        history.forEach(line -> ids.putIfAbsent(line.code(), line.id()));
        return ids;
    }

    /** Every code the grader is allowed to name: the catalog and the history. */
    public Set<String> allowedKpCodes() {
        Set<String> codes = new HashSet<>();
        catalog.forEach(point -> codes.add(point.code()));
        history.forEach(line -> codes.add(line.code()));
        return codes;
    }

    /** One history line as the grader reads it: words only, no number that stands for mastery. */
    public static String render(HistoryLine line) {
        StringBuilder text = new StringBuilder(line.code()).append(" [").append(line.source()).append("] ")
                .append(line.level());
        if (line.trend() != null) text.append("; trend: ").append(line.trend());
        if (!line.recentErrors().isEmpty()) {
            text.append("; recent errors: ");
            for (int index = 0; index < line.recentErrors().size(); index++) {
                ErrorCount error = line.recentErrors().get(index);
                text.append(index > 0 ? ", " : "").append(error.code()).append(" x").append(error.count());
            }
        }
        if (line.reviewPending()) text.append("; review pending");
        return text.toString();
    }
}
