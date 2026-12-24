package com.ieltspath.grading.infrastructure.config;

import com.ieltspath.grading.application.speaking.service.SpeakingGradingPolicy;
import com.ieltspath.grading.application.speaking.service.SpeakingSettings;
import com.ieltspath.grading.application.writing.service.WritingGradingPolicy;
import com.ieltspath.grading.application.writing.service.WritingSettings;
import com.ieltspath.grading.infrastructure.client.AzureSpeechSettings;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties({WritingSettings.class, WritingGradingPolicy.class, SpeakingSettings.class,
        SpeakingGradingPolicy.class, AzureSpeechSettings.class})
public class GradingSettingsConfig {
}
