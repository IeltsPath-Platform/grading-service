package com.ieltspath.grading.application.writing.service;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.ieltspath.events.grading.WritingGradeV1;
import com.ieltspath.events.grading.WritingGradingRequestedV1;
import com.ieltspath.grading.domain.writing.vo.EssayPrompt;
import com.ieltspath.grading.domain.writing.vo.WritingGrade;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Translates between the published contract and this service's own model. The two grades have the same fields under the same
 * names, so the values are copied by name; a field missing from the contract fails here instead of being lost silently.
 */
@Component
public class WritingGradeContractMapper {
    private final ObjectMapper byName;

    public WritingGradeContractMapper(ObjectMapper json) {
        this.byName = json.copy().setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    public WritingGradeV1 toContract(WritingGrade grade) {
        return byName.convertValue(grade, WritingGradeV1.class);
    }

    public EssayPrompt toPrompt(WritingGradingRequestedV1.Prompt prompt) {
        return new EssayPrompt(prompt.questionVersionId(), prompt.stem(), prompt.task(), prompt.minWords(),
                prompt.passBand(), prompt.chartFacts(), null, List.of(), prompt.knowledgePointIds(), null,
                prompt.format(), prompt.maxWords(), prompt.checklist().stream().map(item ->
                        new EssayPrompt.ChecklistItem(item.code(), item.knowledgePointId(), item.criterion(),
                                item.required())).toList());
    }
}
