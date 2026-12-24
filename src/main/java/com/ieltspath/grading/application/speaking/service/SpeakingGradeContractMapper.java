package com.ieltspath.grading.application.speaking.service;

import com.ieltspath.events.grading.SpeakingGradeCompletedV1;
import com.ieltspath.events.grading.SpeakingGradeRequestedV1;
import com.ieltspath.grading.application.speaking.exception.SpeakingGradingException;
import com.ieltspath.grading.domain.speaking.service.PronunciationBandMapper;
import com.ieltspath.grading.domain.speaking.service.SpeakingAnalysisSummary;
import com.ieltspath.grading.domain.speaking.vo.SpeakingScope;
import com.ieltspath.grading.domain.speaking.vo.SpeechAnalysis;
import com.ieltspath.grading.domain.speaking.vo.TranscriptQuality;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Between the published events and the grader's own terms. */
@Component
public class SpeakingGradeContractMapper {
    private static final int ALL_CRITERIA = 4;
    private static final int WEAK_WORDS = 10;

    private final SpeakingSettings settings;

    public SpeakingGradeContractMapper(SpeakingSettings settings) {
        this.settings = settings;
    }

    /** {@code analyses} are in the order of the recordings of the request. */
    public SpeakingGradingInput toInput(SpeakingGradeRequestedV1.Data data, List<SpeechAnalysis> analyses) {
        List<SpeakingGradingInput.Answer> answers = new ArrayList<>();
        for (int position = 0; position < analyses.size(); position++) {
            var recording = data.recordings().get(position);
            answers.add(new SpeakingGradingInput.Answer(recording.partNo(), recording.questionNo(), recording.question(),
                    analyses.get(position)));
        }
        return new SpeakingGradingInput(SpeakingScope.valueOf(data.scope()), answers, TranscriptQuality.of(analyses),
                SpeakingAnalysisSummary.of(analyses, PronunciationBandMapper.INTERIM, WEAK_WORDS), learner(data.learner()),
                data.errorTypes().stream()
                        .map(type -> new SpeakingGradingInput.ErrorOption(type.code(), type.name())).toList(),
                settings.maxInputChars());
    }

    private static LearnerContext learner(SpeakingGradeRequestedV1.Learner learner) {
        if (learner == null) return LearnerContext.empty();
        return new LearnerContext(
                learner.catalog().stream().map(point -> new LearnerContext.CatalogPoint(point.id(), point.code(),
                        point.canDo() == null ? "" : point.canDo())).toList(),
                learner.history().stream().map(line -> new LearnerContext.HistoryLine(line.knowledgePointId(), line.code(),
                        line.source(), SpeakingGradeRequestedV1.PRIORITY.equals(line.level()), line.trend(),
                        line.recentErrors().stream()
                                .map(error -> new LearnerContext.ErrorCount(error.code(), error.count())).toList(),
                        line.reviewPending())).toList());
    }

    /**
     * @throws SpeakingGradingException {@code INVALID_RESULT} when the requester needs an overall band and one of the four
     *                                  criteria has none
     */
    public SpeakingGradeCompletedV1.Grade toContract(SpeakingResultAssembler.Assembled assembled,
                                                     SpeakingPromptAssembler.Prepared prepared,
                                                     boolean overallBandRequired) {
        Map<String, Object> display = layer(assembled, "display");
        List<SpeakingGradeCompletedV1.Criterion> criteria = criteria(display);
        BigDecimal overall = assembled.overallBand();
        if (overall == null && overallBandRequired) {
            overall = mean(criteria);
            display.put("overallBand", overall);
        }
        return new SpeakingGradeCompletedV1.Grade(overall, criteria,
                display.get("summary") instanceof String summary ? summary : null, prepared.rubric().code(),
                prepared.rubric().version(), SpeakingPromptAssembler.PROMPT_VERSION, prepared.checksum(), display,
                layer(assembled, "signals"));
    }

    private static List<SpeakingGradeCompletedV1.Criterion> criteria(Map<String, Object> display) {
        List<SpeakingGradeCompletedV1.Criterion> criteria = new ArrayList<>();
        if (!(display.get("criteria") instanceof List<?> rows)) return criteria;
        for (Object row : rows) {
            if (row instanceof Map<?, ?> view && view.get("code") instanceof String code
                    && view.get("band") instanceof BigDecimal band) {
                criteria.add(new SpeakingGradeCompletedV1.Criterion(code, band,
                        view.get("comment") instanceof String comment ? comment : null));
            }
        }
        return criteria;
    }

    /** The mean of the four criteria to the nearest half band; a quarter or three quarters rounds up. */
    private static BigDecimal mean(List<SpeakingGradeCompletedV1.Criterion> criteria) {
        if (criteria.size() != ALL_CRITERIA) throw new SpeakingGradingException(SpeakingGradeCompletedV1.INVALID_RESULT);
        BigDecimal sum = criteria.stream().map(SpeakingGradeCompletedV1.Criterion::band)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return sum.divide(BigDecimal.valueOf(ALL_CRITERIA), 4, RoundingMode.HALF_UP).multiply(BigDecimal.TWO)
                .setScale(0, RoundingMode.HALF_UP).divide(BigDecimal.TWO, 1, RoundingMode.HALF_UP);
    }

    private static Map<String, Object> layer(SpeakingResultAssembler.Assembled assembled, String name) {
        Map<String, Object> copy = new LinkedHashMap<>();
        if (assembled.result().get(name) instanceof Map<?, ?> layer) {
            layer.forEach((key, value) -> copy.put(String.valueOf(key), value));
        }
        return copy;
    }
}
