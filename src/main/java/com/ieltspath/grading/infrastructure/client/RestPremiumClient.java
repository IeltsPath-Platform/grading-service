package com.ieltspath.grading.infrastructure.client;

import com.ieltspath.commonresilience.CallKind;
import com.ieltspath.commonresilience.DownstreamRequestFactory;
import com.ieltspath.commonresilience.ResilientCall;
import com.ieltspath.grading.application.shared.port.PremiumLookup;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.UUID;

@Component
public class RestPremiumClient implements PremiumLookup {
    private static final Logger log = LoggerFactory.getLogger(RestPremiumClient.class);
    private final RestClient restClient;
    private final ResilientCall resilientCall;
    private final GradingServiceToken token;

    private record Premium(boolean premium) { }

    public RestPremiumClient(RestClient.Builder builder,
                             @Value("${grading.access.base-url:http://localhost:8084}") String baseUrl,
                             ResilientCall resilientCall, GradingServiceToken token) {
        this.restClient = builder.clone().requestFactory(DownstreamRequestFactory.create()).baseUrl(baseUrl).build();
        this.resilientCall = resilientCall;
        this.token = token;
    }

    @Override
    public boolean premium(UUID userId) {
        try {
            Premium answer = resilientCall.call("access", CallKind.READ, () -> restClient.get()
                    .uri("/internal/access/users/{userId}/premium", userId)
                    .headers(token::addTo).retrieve().body(Premium.class));
            return answer != null && answer.premium();
        } catch (RuntimeException failure) {
            log.warn("Premium could not be read, the ordinary allowance applies: errorType={}",
                    failure.getClass().getSimpleName());
            return false;
        }
    }
}
