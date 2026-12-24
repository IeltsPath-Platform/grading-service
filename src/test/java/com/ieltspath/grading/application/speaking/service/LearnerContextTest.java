package com.ieltspath.grading.application.speaking.service;

import com.ieltspath.grading.application.speaking.service.LearnerContext.ErrorCount;
import com.ieltspath.grading.application.speaking.service.LearnerContext.HistoryLine;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class LearnerContextTest {
    @Test
    void aHistoryLineIsWordsOnlyWithNoNumberForMasteryOrBands() {
        assertThat(LearnerContext.render(new HistoryLine(UUID.randomUUID(), "S60_FLUENCY", "from writing", false, null,
                List.of(new ErrorCount("SPK_NO_LINKER", 3)), false)))
                .isEqualTo("S60_FLUENCY [from writing] needs consolidation; recent errors: SPK_NO_LINKER x3");
        assertThat(LearnerContext.render(new HistoryLine(UUID.randomUUID(), "S65_GRAMMAR", "speaking", true, "declining",
                List.of(), true))).isEqualTo("S65_GRAMMAR [speaking] priority; trend: declining; review pending");
    }
}
