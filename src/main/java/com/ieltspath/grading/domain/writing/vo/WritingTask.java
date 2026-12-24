package com.ieltspath.grading.domain.writing.vo;

import java.util.List;
import java.util.Optional;

/** Writing tasks graded in lessons; the IELTS tasks each have their own four criteria in response order. */
public enum WritingTask {
    /** Academic Task 1: Task Achievement is judged against the question's chart facts. */
    TASK_1(List.of("TA", "CC", "LR", "GRA")),
    TASK_2(List.of("TR", "CC", "LR", "GRA")),
    /** A few sentences judged against a checklist: no criteria and no band. */
    SHORT(List.of());

    private final List<String> criteria;

    WritingTask(List<String> criteria) {
        this.criteria = criteria;
    }

    public List<String> criteria() {
        return criteria;
    }

    /** The two IELTS tasks, which have a band, a progress history and an examiner. */
    public static List<WritingTask> banded() {
        return List.of(TASK_1, TASK_2);
    }

    public static Optional<WritingTask> parse(String value) {
        for (WritingTask task : values()) {
            if (task.name().equals(value)) return Optional.of(task);
        }
        return Optional.empty();
    }
}
