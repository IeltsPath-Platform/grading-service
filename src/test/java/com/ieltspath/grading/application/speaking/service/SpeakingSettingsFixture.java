package com.ieltspath.grading.application.speaking.service;

/** Settings for tests; production code gets them from {@code grading.speaking.*}. */
public final class SpeakingSettingsFixture {
    private SpeakingSettingsFixture() {
    }

    /** The defaults the service ships with. */
    public static SpeakingSettings defaults() {
        return new SpeakingSettings("speaking-recordings", 6.0, 60_000, 30, 5.0, 4.0, 0.0, 8);
    }
}
