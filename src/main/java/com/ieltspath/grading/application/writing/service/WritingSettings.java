package com.ieltspath.grading.application.writing.service;

import com.ieltspath.grading.domain.writing.service.WritingBandCaps;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.math.BigDecimal;

/** {@code grading.writing.*}: the prompt template and the centre's own rules on top of the model's bands. */
@Validated
@ConfigurationProperties("grading.writing")
public record WritingSettings(
        // Band caps stay off until an examiner has set the thresholds; a null cap switches its rule off.
        @DefaultValue("false") boolean bandCapsEnabled,
        BigDecimal tooShortBandCap,
        BigDecimal offTopicBandCap,
        BigDecimal noOverviewBandCap,
        BigDecimal partialAnswerBandCap,
        BigDecimal noPositionBandCap,
        @DefaultValue("30") @Min(1) @Max(50) int maxCorrections,
        // Prompt template the grader uses; the rubric is always the one Content marks as active.
        @DefaultValue("v3") @Pattern(regexp = "v1|v2|v3") String defaultTemplate,
        // Caps for essays whose errors are in most sentences; they apply only while bandCapsEnabled is true.
        @DefaultValue Density density) {

    @ConstructorBinding
    public WritingSettings {
        density = density == null ? Density.OFF : density;
    }

    /**
     * Shares of the essay at which a density rule fires, and the cap each sets. A null cap switches its rule off. The
     * shares are fractions: 0.8 means errors in at least four sentences in five.
     */
    public record Density(
            @DefaultValue("0.8") BigDecimal grammarShare,
            @DefaultValue("0.5") BigDecimal vocabularyShare,
            @DefaultValue("0.5") BigDecimal wrongDataShare,
            BigDecimal grammarBandCap,
            BigDecimal vocabularyBandCap,
            BigDecimal wrongDataBandCap,
            BigDecimal wrongDataOverviewBandCap,
            @DefaultValue("0.3") BigDecimal coherenceShare,
            BigDecimal coherenceBandCap,
            @DefaultValue("0.5") BigDecimal impedingGrammarShare,
            BigDecimal impedingGrammarBandCap) {
        public static final Density OFF = new Density(null, null, null, null, null, null, null, null, null, null, null);

        public WritingBandCaps.DensityRules rules() {
            return new WritingBandCaps.DensityRules(grammarShare, vocabularyShare, coherenceShare, impedingGrammarShare,
                    wrongDataShare, grammarBandCap, vocabularyBandCap, coherenceBandCap, impedingGrammarBandCap,
                    wrongDataBandCap, wrongDataOverviewBandCap);
        }
    }

    /** The settings without density rules. */
    public WritingSettings(boolean bandCapsEnabled, BigDecimal tooShortBandCap, BigDecimal offTopicBandCap,
                           BigDecimal noOverviewBandCap, BigDecimal partialAnswerBandCap, BigDecimal noPositionBandCap,
                           int maxCorrections, String defaultTemplate) {
        this(bandCapsEnabled, tooShortBandCap, offTopicBandCap, noOverviewBandCap, partialAnswerBandCap,
                noPositionBandCap, maxCorrections, defaultTemplate, Density.OFF);
    }

    /** Settings for a grader built without Spring, as unit tests do: caps off and the first prompt template. */
    public static WritingSettings defaults() {
        return new WritingSettings(false, null, null, null, null, null, 30, "v1");
    }
}
