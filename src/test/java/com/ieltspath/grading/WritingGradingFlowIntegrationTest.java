package com.ieltspath.grading;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ieltspath.events.grading.GradingMessaging;
import com.ieltspath.events.grading.WritingGradingCompletedV1;
import com.ieltspath.events.grading.WritingGradingRequestedV1;
import com.ieltspath.events.user.UserDeletedV1;
import com.ieltspath.events.user.UserMessaging;
import com.ieltspath.grading.infrastructure.messaging.WritingGradingMessagingConfig;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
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
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The whole way of an essay: request queue, database, Content, the model, outbox and the result queue of the requester. */
@AutoConfigureMockMvc
@AutoConfigureObservability
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(properties = {"app.outbox.relay.poll-interval=PT0.2S", "grading.worker.poll-ms=100",
        "grading.writing-queue.retry-delay=PT0.2S", "grading.writing-queue.max-attempts=3",
        "grading.writing-queue.daily-limit=1", "grading.user-deletion.poll-delay-ms=200",
        "grading.llm.api-key=test-key", "grading.llm.model=test-model"})
class WritingGradingFlowIntegrationTest extends GradingIntegrationSupport {
    private static final String RESULTS = "test.writing-completed";
    private static final String ESSAY = "Trees cool the air. People enjoys parks. Cities should plant more of them.";
    private static final AtomicInteger MODEL_CALLS = new AtomicInteger();
    /** Error statuses the model answers with before it starts to work. */
    private static final ConcurrentLinkedQueue<Integer> MODEL_FAILURES = new ConcurrentLinkedQueue<>();
    private static volatile String contentAuthorization;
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
        registry.add("grading.access.base-url", () -> url);
        registry.add("grading.llm.base-url", () -> url + "/llm");
    }

    @Autowired RabbitTemplate rabbit;
    @Autowired AmqpAdmin admin;
    @Autowired ObjectMapper json;
    @Autowired MockMvc mvc;

    @BeforeEach
    void emptyResultQueue() {
        Queue results = new Queue(RESULTS);
        admin.declareQueue(results);
        admin.declareBinding(BindingBuilder.bind(results).to(new TopicExchange(GradingMessaging.EXCHANGE))
                .with(GradingMessaging.writingCompletedRoutingKey("learning")));
        admin.purgeQueue(RESULTS);
        MODEL_CALLS.set(0);
        MODEL_FAILURES.clear();
    }

    @AfterAll
    static void stopDownstream() {
        DOWNSTREAM.stop(0);
    }

    @Test
    void anEssayIsGradedAndItsResultReachesTheServiceThatAsked() throws Exception {
        var request = request(UUID.randomUUID(), UUID.randomUUID(), true, ESSAY);
        send(request);

        var result = nextResult();

        assertEquals(WritingGradingCompletedV1.GRADED, result.data().status());
        assertEquals(request.eventId(), result.data().requestId());
        assertEquals(request.data().subjectId(), result.data().subjectId());
        assertEquals("IELTS_ESSAY@2+tplv3", result.data().promptVersion());
        assertEquals("test-model", result.data().grade().model());
        assertEquals(4, result.data().grade().criteria().size());
        assertEquals("People enjoys", result.data().grade().corrections().getFirst().excerpt());
        assertTrue(contentAuthorization.startsWith("Bearer "), "Content sees which service asks");
        mvc.perform(get("/actuator/prometheus")).andExpect(status().isOk())
                .andExpect(content().string(containsString("grading_writing_results_total")))
                .andExpect(content().string(containsString("grading_writing_waiting")))
                .andExpect(content().string(containsString("outbox_pending")));
    }

    @Test
    void aRequestDeliveredAgainGetsTheSameResultWithoutASecondModelCall() throws Exception {
        var request = request(UUID.randomUUID(), UUID.randomUUID(), true, ESSAY);
        send(request);
        var first = nextResult();

        send(request);
        var again = nextResult();

        assertEquals(first, again);
        assertEquals(1, MODEL_CALLS.get());
        assertEquals(1, jdbc.queryForObject("SELECT used FROM daily_usage", Integer.class));
    }

    @Test
    void aModelThatIsDownForAMomentCostsNoEssay() throws Exception {
        MODEL_FAILURES.addAll(List.of(503, 503));
        send(request(UUID.randomUUID(), UUID.randomUUID(), true, ESSAY));

        assertEquals(WritingGradingCompletedV1.GRADED, nextResult().data().status());
        assertEquals(3, MODEL_CALLS.get());
        assertEquals(1, jdbc.queryForObject("SELECT used FROM daily_usage", Integer.class));
    }

    @Test
    void aModelThatStaysDownEndsInAFailedResultAndGivesTheAllowanceBack() throws Exception {
        MODEL_FAILURES.addAll(List.of(503, 503, 503));
        send(request(UUID.randomUUID(), UUID.randomUUID(), true, ESSAY));

        var result = nextResult().data();

        assertEquals(WritingGradingCompletedV1.FAILED, result.status());
        assertEquals("LLM_UNAVAILABLE", result.failureCode());
        assertNull(result.grade());
        assertEquals(0, jdbc.queryForObject("SELECT used FROM daily_usage", Integer.class));
    }

    @Test
    void theEssayAboveTheDailyAllowanceIsRefusedButOneThatDoesNotCountIsGraded() throws Exception {
        UUID user = UUID.randomUUID();
        send(request(UUID.randomUUID(), user, true, ESSAY));
        assertEquals(WritingGradingCompletedV1.GRADED, nextResult().data().status());

        send(request(UUID.randomUUID(), user, true, ESSAY));
        assertEquals("DAILY_LIMIT_REACHED", nextResult().data().failureCode());

        send(request(UUID.randomUUID(), user, false, ESSAY));
        assertEquals(WritingGradingCompletedV1.GRADED, nextResult().data().status());
    }

    @Test
    void aMessageThatBreaksTheContractGoesToTheDeadLetterQueue() {
        send("{\"event_type\":\"grading.writing-requested.v1\"}".getBytes(StandardCharsets.UTF_8),
                GradingMessaging.EXCHANGE, GradingMessaging.WRITING_REQUESTED_ROUTING_KEY);

        assertNotNull(rabbit.receive(WritingGradingMessagingConfig.DEAD_LETTER_QUEUE, 10_000));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM writing_gradings", Integer.class));
    }

    @Test
    void anEssayOfADeletedAccountIsNeitherKeptNorGraded() throws Exception {
        UUID user = UUID.randomUUID();
        send(json.writeValueAsBytes(new UserDeletedV1(UUID.randomUUID(), UserDeletedV1.EVENT_TYPE, Instant.now(), user)),
                UserMessaging.EXCHANGE, UserMessaging.USER_DELETED_ROUTING_KEY);
        await().until(() -> jdbc.queryForObject("SELECT count(*) FROM user_deletion_jobs WHERE status = 'DONE'",
                Integer.class) == 1);

        send(request(UUID.randomUUID(), user, false, ESSAY));

        assertNull(rabbit.receive(RESULTS, 1_500));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM writing_gradings", Integer.class));
        assertEquals(0, MODEL_CALLS.get());
    }

    private void send(WritingGradingRequestedV1 request) throws IOException {
        send(json.writeValueAsBytes(request), GradingMessaging.EXCHANGE, GradingMessaging.WRITING_REQUESTED_ROUTING_KEY);
    }

    private void send(byte[] body, String exchange, String routingKey) {
        rabbit.send(exchange, routingKey, MessageBuilder.withBody(body).setContentType("application/json").build());
    }

    private WritingGradingCompletedV1 nextResult() throws IOException {
        Message message = rabbit.receive(RESULTS, 20_000);
        assertNotNull(message, "no result arrived");
        return json.readValue(message.getBody(), WritingGradingCompletedV1.class);
    }

    private static HttpServer downstream() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/internal/learning-content/rubrics/active", exchange -> {
                contentAuthorization = exchange.getRequestHeaders().getFirst("Authorization");
                answer(exchange, 200, rubric());
            });
            server.createContext("/internal/learning-content/error-types", exchange -> answer(exchange, 200, """
                    [{"code":"GRAMMAR","name":"Grammar","category":"GRAMMAR","severity":1,"fixHint":"Fix it",
                      "aFieldThisServiceDoesNotKnow":true}]"""));
            server.createContext("/internal/learning-content/topic-sequence", exchange -> answer(exchange, 200, "[]"));
            server.createContext("/internal/access/users", exchange -> answer(exchange, 200, "{\"premium\":false}"));
            server.createContext("/llm/chat/completions", exchange -> {
                MODEL_CALLS.incrementAndGet();
                Integer failure = MODEL_FAILURES.poll();
                if (failure != null) answer(exchange, failure, "{}");
                else answer(exchange, 200, new ObjectMapper().writeValueAsString(Map.of("choices",
                        List.of(Map.of("message", Map.of("content", grade()))))));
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

    private static String rubric() {
        return """
                {"code":"IELTS_ESSAY","task":"TASK_2","version":2,"sourceNote":"source",
                 "systemPrompt":"Grade the essay.","examples":[],"criteria":[%s]}
                """.formatted(perCriterion("""
                {"code":"%s","name":"Name","description":"Text","sortOrder":1,
                 "bandDescriptors":[{"band":6.0,"descriptor":"Descriptor"}]}"""));
    }

    private static String grade() {
        return """
                {"criteria":[%s],
                 "corrections":[{"excerpt":"People enjoys","suggestion":"People enjoy","errorCode":"GRAMMAR"}],
                 "summary":"Clear position.","focus":[]}
                """.formatted(perCriterion("""
                {"code":"%s","band":6,"strengths":["Good"],"improvements":["More"]}"""));
    }

    private static String perCriterion(String template) {
        return String.join(",", List.of("TR", "CC", "LR", "GRA").stream().map(template::formatted).toList());
    }
}
