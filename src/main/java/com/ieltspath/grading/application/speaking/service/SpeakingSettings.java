package com.ieltspath.grading.application.speaking.service;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * {@code grading.speaking.*}. Values marked "interim" have no calibration behind them and are to be settled with
 * examiners: {@code passBand}, the band caps and {@code minTotalWords}.
 */
@Validated
@ConfigurationProperties("grading.speaking")
public record SpeakingSettings(
        /** The bucket Learning and Assessment store the recordings in. */
        @DefaultValue("speaking-recordings") @NotBlank String bucket,
        @DefaultValue("6.0") double passBand,
        @DefaultValue("60000") @Min(1000) int maxInputChars,
        /** Interim: fewer spoken words than this in all the answers means they are too short to grade fairly. */
        @DefaultValue("30") @Min(1) int minTotalWords,
        /** Interim: the highest band a criterion can get when the answers are flagged too short. */
        @DefaultValue("5.0") @Min(0) @Max(9) double tooShortBandCap,
        /** Interim: the highest band when the answers do not address the questions. */
        @DefaultValue("4.0") @Min(0) @Max(9) double offTopicBandCap,
        /** The highest band when an answer is not in English: 0, since the learner is told it could not be marked. */
        @DefaultValue("0.0") @Min(0) @Max(9) double notEnglishBandCap,
        /**
         * How many recordings of one request are analysed at once. The cap of the speech settings applies across all
         * requests, and an analysis that waits longer than the speech timeout for a free place ends as SPEECH_BUSY.
         */
        @DefaultValue("8") @Min(1) @Max(16) int analysisParallelism) {
}
