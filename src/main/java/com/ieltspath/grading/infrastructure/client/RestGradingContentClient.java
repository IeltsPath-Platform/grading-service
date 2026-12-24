package com.ieltspath.grading.infrastructure.client;

import com.ieltspath.commonresilience.CallKind;
import com.ieltspath.commonresilience.DownstreamRequestFactory;
import com.ieltspath.commonresilience.DownstreamUnavailableException;
import com.ieltspath.commonresilience.ResilientCall;
import com.ieltspath.grading.application.shared.exception.ContentUnavailableException;
import com.ieltspath.grading.application.shared.port.GradingContent;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.util.List;

/**
 * Reads the rubric, the error codes and the knowledge points from Content. The topic sequence is long and only gives names
 * to points, so it is kept for a minute; the rubric and the codes decide the grade and are read for every essay.
 */
@Component
public class RestGradingContentClient implements GradingContent {
    private static final String PATH = "/internal/learning-content";
    private final RestClient restClient;
    private final ResilientCall resilientCall;
    private final GradingServiceToken token;
    private final long topicTtlNanos;
    private volatile CachedTopics topics;

    private record CachedTopics(List<Topic> value, long readAt) { }

    public RestGradingContentClient(RestClient.Builder builder,
                                    @Value("${grading.content.base-url:http://localhost:8082}") String baseUrl,
                                    @Value("${grading.content.topic-ttl:PT1M}") Duration topicTtl,
                                    ResilientCall resilientCall, GradingServiceToken token) {
        this.restClient = builder.clone().requestFactory(DownstreamRequestFactory.create()).baseUrl(baseUrl).build();
        this.resilientCall = resilientCall;
        this.token = token;
        this.topicTtlNanos = topicTtl.toNanos();
    }

    @Override
    public Rubric getActiveRubric(String task) {
        return get("/rubrics/active?task={task}", new ParameterizedTypeReference<>() { }, task);
    }

    @Override
    public List<ErrorType> activeErrorTypes(String skill) {
        return get("/error-types?skill={skill}", new ParameterizedTypeReference<>() { }, skill);
    }

    @Override
    public List<Topic> getTopicSequence() {
        CachedTopics cached = topics;
        if (cached != null && System.nanoTime() - cached.readAt() < topicTtlNanos) return cached.value();
        List<Topic> read = get("/topic-sequence", new ParameterizedTypeReference<>() { });
        topics = new CachedTopics(read, System.nanoTime());
        return read;
    }

    private <T> T get(String path, ParameterizedTypeReference<T> type, Object... variables) {
        try {
            T body = resilientCall.call("content", CallKind.READ, () -> restClient.get().uri(PATH + path, variables)
                    .headers(token::addTo).retrieve().body(type));
            if (body == null) throw new ContentUnavailableException();
            return body;
        } catch (RestClientException | DownstreamUnavailableException failure) {
            throw new ContentUnavailableException();
        }
    }
}
