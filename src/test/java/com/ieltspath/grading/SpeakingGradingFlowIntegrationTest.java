package com.ieltspath.grading;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ieltspath.commonstorage.ObjectStorage;
import com.ieltspath.events.grading.GradingMessaging;
import com.ieltspath.events.grading.SpeakingGradeCompletedV1;
import com.ieltspath.events.grading.SpeakingGradeRequestedV1;
import com.ieltspath.grading.application.speaking.exception.SpeechUnavailableException;
import com.ieltspath.grading.application.speaking.port.SpeechAnalysisClient;
import com.ieltspath.grading.domain.speaking.vo.SpeechAnalysis;
import com.ieltspath.grading.domain.speaking.vo.SpeechSegment;
import com.ieltspath.grading.domain.speaking.vo.SpokenWord;
import com.ieltspath.grading.infrastructure.messaging.SpeakingGradingMessagingConfig;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The whole way of spoken answers: request queue, storage, speech service, the model, outbox and the result queue. */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(properties = {"app.outbox.relay.poll-interval=PT0.2S", "grading.worker.poll-ms=100",
        "grading.speaking-queue.retry-delay=PT0.2S", "grading.speaking-queue.max-attempts=3",
        "resilience4j.retry.instances.llm.wait-duration=10ms",
        "grading.llm.api-key=test-key", "grading.llm.model=test-model"})
class SpeakingGradingFlowIntegrationTest extends GradingIntegrationSupport {
    private static final String RESULTS = "test.speaking-completed";
    private static final AtomicInteger MODEL_CALLS = new AtomicInteger();
    private static volatile boolean modelDown;
    private static final HttpServer DOWNSTREAM = downstream();

    @Container
    static final GenericContainer<?> RABBITMQ = new GenericContainer<>("rabbitmq:3.13-alpine")
            .withExposedPorts(5672).waitingFor(Wait.forLogMessage(".*Server startup complete.*", 1));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.rabbitmq.host", RABBITMQ::getHost);
        registry.add("spring.rabbitmq.port", () -> RABBITMQ.getMappedPort(5672));
        registry.add("spring.rabbitmq.username", () -> "guest");
        registry.add("spring.rabbitmq.password", () -> "guest");
        String url = "http://localhost:" + DOWNSTREAM.getAddress().getPort();
        registry.add("grading.content.base-url", () -> url);
        registry.add("grading.llm.base-url", () -> url + "/llm");
    }

    @MockitoBean ObjectStorage storage;
    @MockitoBean SpeechAnalysisClient speech;
    @Autowired RabbitTemplate rabbit;
    @Autowired AmqpAdmin admin;
    @Autowired ObjectMapper json;
    @Autowired CircuitBreakerRegistry breakers;

    @BeforeEach
    void everythingWorks() {
        Queue results = new Queue(RESULTS);
        admin.declareQueue(results);
        admin.declareBinding(BindingBuilder.bind(results).to(new TopicExchange(GradingMessaging.EXCHANGE))
                .with(GradingMessaging.speakingCompletedRoutingKey("assessment")));
        admin.purgeQueue(RESULTS);
        MODEL_CALLS.set(0);
        modelDown = false;
        // The test with a model that is down leaves the breaker open for the next one.
        breakers.circuitBreaker("llm").reset();
        when(storage.download(anyString(), anyString())).thenReturn(new byte[]{1, 2, 3});
        when(speech.available()).thenReturn(true);
        when(speech.analyze(any(), any())).thenReturn(
                spoken("I think my teacher was very kind because she taught me English every day"));
    }

    @AfterAll
    static void stopDownstream() {
        DOWNSTREAM.stop(0);
    }

    @Test
    void spokenAnswersAreGradedAndTheResultReachesTheServiceThatAsked() throws Exception {
        var request = speakingRequest(UUID.randomUUID(), UUID.randomUUID(), "Tell me about a teacher.", "Why?", "When?");
        send(request);

        var data = nextResult().data();

        assertEquals(SpeakingGradeCompletedV1.GRADED, data.status());
        assertEquals(request.eventId(), data.requestId());
        assertEquals(request.data().subjectId(), data.subjectId());
        assertEquals(4, data.grade().criteria().size());
        assertNotNull(data.grade().overallBand());
        assertEquals("IELTS_SPEAKING", data.grade().rubricCode());
        assertEquals(3, ((List<?>) data.grade().display().get("transcripts")).size());
        assertEquals(5, MODEL_CALLS.get());
        verify(storage, times(3)).download(any(), any());
    }

    @Test
    void aRequestDeliveredAgainGetsTheSameResultWithoutASecondGrading() throws Exception {
        var request = speakingRequest(UUID.randomUUID(), UUID.randomUUID(), "Tell me about a teacher.");
        send(request);
        var first = nextResult();

        send(request);

        assertEquals(first, nextResult());
        assertEquals(5, MODEL_CALLS.get());
    }

    @Test
    void anotherAttemptAnalysesOnlyTheRecordingThatFailed() throws Exception {
        when(speech.analyze(any(), any())).thenReturn(spoken("one two three four five six seven eight nine ten"))
                .thenThrow(new SpeechUnavailableException("SPEECH_TIMEOUT", true))
                .thenReturn(spoken("ten nine eight seven six five four three two one"));
        send(speakingRequest(UUID.randomUUID(), UUID.randomUUID(), "First?", "Second?"));

        assertEquals(SpeakingGradeCompletedV1.GRADED, nextResult().data().status());
        verify(speech, times(3)).analyze(any(), any());
    }

    @Test
    void aModelThatStaysDownEndsInAFailedResultAndTheRecordingsWereAnalysedOnce() throws Exception {
        modelDown = true;
        send(speakingRequest(UUID.randomUUID(), UUID.randomUUID(), "First?"));

        var data = nextResult().data();

        assertEquals(SpeakingGradeCompletedV1.FAILED, data.status());
        assertEquals(SpeakingGradeCompletedV1.LLM_FAILED, data.failureCode());
        assertNull(data.grade());
        verify(speech, times(1)).analyze(any(), any());
    }

    @Test
    void aMessageThatBreaksTheContractGoesToTheDeadLetterQueue() {
        rabbit.send(GradingMessaging.EXCHANGE, GradingMessaging.SPEAKING_REQUESTED_ROUTING_KEY,
                MessageBuilder.withBody("{\"event_type\":\"grading.speaking-requested.v1\"}".getBytes(StandardCharsets.UTF_8))
                        .setContentType("application/json").build());

        assertNotNull(rabbit.receive(SpeakingGradingMessagingConfig.DEAD_LETTER_QUEUE, 10_000));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM speaking_gradings", Integer.class));
    }

    private void send(SpeakingGradeRequestedV1 request) throws IOException {
        rabbit.send(GradingMessaging.EXCHANGE, GradingMessaging.SPEAKING_REQUESTED_ROUTING_KEY,
                MessageBuilder.withBody(json.writeValueAsBytes(request)).setContentType("application/json").build());
    }

    private SpeakingGradeCompletedV1 nextResult() throws IOException {
        Message message = rabbit.receive(RESULTS, 30_000);
        assertNotNull(message, "no result arrived");
        return json.readValue(message.getBody(), SpeakingGradeCompletedV1.class);
    }

    private static SpeechAnalysis spoken(String text) {
        List<SpokenWord> words = new ArrayList<>();
        for (String token : text.split(" ")) words.add(new SpokenWord(token, words.size() * 400L, 350, 90, "None"));
        return new SpeechAnalysis(List.of(new SpeechSegment(text, 90, 90, null, 100, 90, 0.95, words)));
    }

    private static HttpServer downstream() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.createContext("/internal/learning-content/rubrics/active", exchange -> answer(exchange, 200, rubric()));
            server.createContext("/llm/chat/completions", exchange -> {
                String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                MODEL_CALLS.incrementAndGet();
                if (modelDown) answer(exchange, 503, "{}");
                else answer(exchange, 200, new ObjectMapper().writeValueAsString(Map.of("choices",
                        List.of(Map.of("message", Map.of("content", modelAnswer(request)))))));
            });
            server.start();
            return server;
        } catch (IOException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static void answer(HttpExchange exchange, int status, String body) throws IOException {
        exchange.getRequestBody().readAllBytes();
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    /** The five calls of a grade are told apart by their system prompts. */
    private static String modelAnswer(String request) {
        for (String code : List.of("FC", "LR", "GRA")) {
            if (request.contains("You are grading one criterion of an IELTS Speaking practice test: " + code)) {
                return "{\"criteria\":[{\"code\":\"" + code + "\",\"band\":6,\"comment\":\"ok\",\"strengths\":[],"
                        + "\"weaknesses\":[],\"evidence\":[]}],\"errors\":[]}";
            }
        }
        return request.contains("part-by-part notes")
                ? "{\"partNotes\":[],\"flags\":{\"onTopic\":true,\"englishOnly\":true,\"tooShort\":false},"
                        + "\"transcriptReliability\":{\"level\":\"HIGH\",\"reason\":\"clean\"},\"kpObservations\":[]}"
                : "{\"summary\":\"Good overall.\",\"focus\":[]}";
    }

    private static String rubric() {
        String criterion = """
                {"code":"%s","name":"Name","description":"Text","sortOrder":1,
                 "bandDescriptors":[{"band":5.0,"descriptor":"Weak"},{"band":6.0,"descriptor":"Fair"}]}""";
        return """
                {"code":"IELTS_SPEAKING","task":"SPEAKING","version":2,"sourceNote":"source",
                 "systemPrompt":"Grade the answers.","examples":[],"criteria":[%s]}
                """.formatted(String.join(",", List.of("FC", "LR", "GRA", "PR").stream().map(criterion::formatted).toList()));
    }
}
