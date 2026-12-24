package com.ieltspath.grading.application.shared.port;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * What the graders read from Content: the rubric of a task, the error codes and the knowledge points. Every method throws
 * {@link com.ieltspath.grading.application.shared.exception.ContentUnavailableException} when Content does not answer.
 */
public interface GradingContent {
    /** The rubric Content marks as active for a task. */
    Rubric getActiveRubric(String task);

    /** The approved error codes that apply to a skill, for example {@code WRITING}. */
    List<ErrorType> activeErrorTypes(String skill);

    /** Every topic with its knowledge points; used to name points, never to decide a band. */
    List<Topic> getTopicSequence();

    record Rubric(String code, String task, int version, String sourceNote, String systemPrompt,
                  List<RubricCriterion> criteria, List<RubricExample> examples) {
        public Rubric(String code, String task, int version, String sourceNote, List<RubricCriterion> criteria,
                      List<RubricExample> examples) {
            this(code, task, version, sourceNote, null, criteria, examples);
        }
    }

    /** {@code knowledgePointId} is the point the criterion is evidence for; null when Content does not map it. */
    record RubricCriterion(String code, String name, String description, int sortOrder,
                           List<RubricBandDescriptor> bandDescriptors, UUID knowledgePointId) {
        public RubricCriterion(String code, String name, String description, int sortOrder,
                               List<RubricBandDescriptor> bandDescriptors) {
            this(code, name, description, sortOrder, bandDescriptors, null);
        }
    }

    record RubricBandDescriptor(BigDecimal band, String descriptor) { }

    record RubricExample(BigDecimal band, String prompt, String essay, String commentary) { }

    /**
     * {@code modelDefinition} is the English definition shown to the model, null when Content has none.
     * {@code writingTasks} lists TASK_1 or TASK_2; an empty list means both.
     */
    record ErrorType(String code, String name, String category, int severity, String fixHint, UUID knowledgePointId,
                     String modelDefinition, List<String> writingTasks, Boolean modelSelectable) {
        public ErrorType {
            writingTasks = writingTasks == null ? List.of() : List.copyOf(writingTasks);
        }

        public ErrorType(String code, String name, String category, int severity, String fixHint, UUID knowledgePointId,
                         String modelDefinition, List<String> writingTasks) {
            this(code, name, category, severity, fixHint, knowledgePointId, modelDefinition, writingTasks, null);
        }

        public ErrorType(String code, String name, String category, int severity, String fixHint, UUID knowledgePointId) {
            this(code, name, category, severity, fixHint, knowledgePointId, null, List.of());
        }

        public ErrorType(String code, String name, String category, int severity, String fixHint) {
            this(code, name, category, severity, fixHint, null);
        }

        /**
         * False for a code that describes the whole essay (no overview, no position): the model is not offered it, because
         * it has no passage to quote. A missing flag reads as selectable.
         */
        public boolean selectableByModel() {
            return !Boolean.FALSE.equals(modelSelectable);
        }

        /** A short writing prompt accepts every approved code: Content only scopes a code to the two IELTS tasks. */
        public boolean appliesToWritingTask(String task) {
            return "SHORT".equals(task) || writingTasks.isEmpty() || writingTasks.contains(task);
        }
    }

    record Topic(String code, List<KnowledgePoint> knowledgePoints) { }

    record KnowledgePoint(UUID id, String code, String name, String description, boolean hasPracticeSet, String canDo) {
        public KnowledgePoint(UUID id, String code, String name, String description, boolean hasPracticeSet) {
            this(id, code, name, description, hasPracticeSet, null);
        }
    }
}
