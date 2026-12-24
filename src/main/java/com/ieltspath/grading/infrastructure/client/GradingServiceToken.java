package com.ieltspath.grading.infrastructure.client;

import com.ieltspath.commonobservability.Correlation;
import com.ieltspath.commonsecurity.header.SecurityHeaders;
import com.ieltspath.commonsecurity.jwt.ServiceTokenIssuer;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * The headers of every call this service makes. Grading never runs inside a learner's request, so each call carries a
 * short-lived token that names this service and holds no learner identity.
 */
@Component
class GradingServiceToken {
    private static final String SERVICE = "grading-service";
    private final ServiceTokenIssuer issuer;

    GradingServiceToken(ServiceTokenIssuer issuer) {
        this.issuer = issuer;
    }

    void addTo(HttpHeaders headers) {
        headers.setBearerAuth(issuer.token(SERVICE));
        String correlation = Correlation.current();
        headers.set(SecurityHeaders.CORRELATION_ID, correlation == null ? UUID.randomUUID().toString() : correlation);
    }
}
