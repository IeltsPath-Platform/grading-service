package com.ieltspath.grading.domain.speaking.vo;

import java.util.List;
import java.util.function.ToDoubleFunction;

/**
 * What the speech service made of one recording, in this system's own terms: the transcript and the pronunciation
 * scores, segment by segment. Nothing here names the service that produced it.
 *
 * @param language the language the start of the recording was identified as (a tag such as {@code vi-VN}); null when it
 *                 was not identified, which includes every analysis stored before identification existed
 */
public record SpeechAnalysis(List<SpeechSegment> segments, String language) {
    public SpeechAnalysis {
        segments = segments == null ? List.of() : List.copyOf(segments);
        language = language == null || language.isBlank() ? null : language;
    }

    public SpeechAnalysis(List<SpeechSegment> segments) {
        this(segments, null);
    }

    public SpeechAnalysis withLanguage(String identified) {
        return new SpeechAnalysis(segments, identified);
    }

    /** True only when the recording was identified as a language other than English; unknown is not accused. */
    public boolean notEnglish() {
        return language != null && !language.regionMatches(true, 0, "en", 0, 2);
    }

    /**
     * Below this mean confidence the recogniser, set to English, was guessing: speech in another language comes out at
     * about 0.6, English with a strong accent stays above 0.75.
     */
    static final double GUESSING_CONFIDENCE = 0.70;

    /**
     * Identified as another language, or, when identification gave no answer, recognised with so little confidence that
     * it was not English. An answer identified as English is never accused, whatever its confidence.
     */
    public boolean probablyNotEnglish() {
        if (notEnglish()) return true;
        if (language != null) return false;
        Double confidence = meanConfidence();
        return confidence != null && confidence < GUESSING_CONFIDENCE;
    }

    public String transcript() {
        return String.join(" ", segments.stream().map(SpeechSegment::text).filter(text -> !text.isBlank()).toList());
    }

    public List<SpokenWord> words() {
        return segments.stream().flatMap(segment -> segment.words().stream()).toList();
    }

    public boolean isEmpty() {
        return words().isEmpty();
    }

    /** Mean ASR confidence weighted by recognized words; null when the provider did not return confidence. */
    public Double meanConfidence() {
        double total = 0;
        double weight = 0;
        for (SpeechSegment segment : segments) {
            if (segment.confidence() == null) continue;
            int words = Math.max(1, segment.words().size());
            total += segment.confidence() * words;
            weight += words;
        }
        return weight == 0 ? null : total / weight;
    }

    public double lowPronunciationWordRatio() {
        List<SpokenWord> words = words();
        return words.isEmpty() ? 0 : (double) words.stream().filter(word -> word.accuracy() < 60).count() / words.size();
    }

    /** Mean of the segments' accuracy, each weighted by its number of words; 0 when nothing was heard. */
    public double accuracy() {
        return weighted(SpeechSegment::accuracy);
    }

    public double fluency() {
        return weighted(SpeechSegment::fluency);
    }

    public double pronunciation() {
        return weighted(SpeechSegment::pronunciation);
    }

    /** Null when no segment has a prosody score. */
    public Double prosody() {
        double total = 0;
        double weight = 0;
        for (SpeechSegment segment : segments) {
            if (segment.prosody() == null) continue;
            total += segment.prosody() * segment.words().size();
            weight += segment.words().size();
        }
        return weight == 0 ? null : total / weight;
    }

    private double weighted(ToDoubleFunction<SpeechSegment> score) {
        double total = 0;
        double weight = 0;
        for (SpeechSegment segment : segments) {
            total += score.applyAsDouble(segment) * segment.words().size();
            weight += segment.words().size();
        }
        return weight == 0 ? 0 : total / weight;
    }
}
