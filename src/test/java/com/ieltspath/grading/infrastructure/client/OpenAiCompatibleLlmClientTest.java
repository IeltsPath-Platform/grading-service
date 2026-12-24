package com.ieltspath.grading.infrastructure.client;

import com.ieltspath.commonllm.LlmClientFactory;
import com.ieltspath.commonllm.LlmEndpoint;
import com.ieltspath.commonresilience.ResilientCall;
import com.ieltspath.grading.application.shared.exception.LlmUnavailableException;
import com.ieltspath.grading.application.shared.port.LlmClient;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

@ExtendWith(OutputCaptureExtension.class)
class OpenAiCompatibleLlmClientTest {
    private static final String BASE_URL = "http://llm.test/v1";
    private static final int MAX_TOKENS = 8192;

    private record Setup(OpenAiCompatibleLlmClient client, MockRestServiceServer server) {}

    private static Setup client(String model, String effort) {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        LlmEndpoint endpoint = new LlmEndpoint(BASE_URL, "test-key", model, effort, Duration.ofSeconds(20), MAX_TOKENS);
        return new Setup(new OpenAiCompatibleLlmClient(factory().create(endpoint, "grading-service", builder.build()), true,
                model), server);
    }

    private static LlmClientFactory factory() {
        return new LlmClientFactory(RestClient.builder(), ResilientCall.isolatedDefault(), new SimpleMeterRegistry());
    }

    private static String reply(String content) {
        return "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":%s}}]}".formatted(content);
    }

    @Test
    void theDefaultOutputBudgetIsKeptAndAnExplicitBudgetReplacesIt() {
        Setup setup = client("gpt-4o-mini", "");
        setup.server().expect(requestTo(BASE_URL + "/chat/completions"))
                .andExpect(jsonPath("$.max_tokens").value(MAX_TOKENS))
                .andRespond(withSuccess(reply("\"x\""), MediaType.APPLICATION_JSON));
        setup.server().expect(requestTo(BASE_URL + "/chat/completions")).andExpect(jsonPath("$.max_tokens").value(12000))
                .andRespond(withSuccess(reply("\"y\""), MediaType.APPLICATION_JSON));

        assertEquals("x", setup.client().completeJson("s", "u"));
        assertEquals("y", setup.client().completeJson("s", "u", new LlmClient.Budget(12000, 0)));
        setup.server().verify();
    }

    @Test
    void theConfiguredOutputBudgetIsSentWhenTheCallerNamesNone() throws IOException {
        var seen = new java.util.concurrent.atomic.AtomicReference<String>();
        var http = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/v1/chat/completions", exchange -> {
            seen.set(new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            byte[] body = reply("\"ok\"").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        http.start();
        try {
            var client = new OpenAiCompatibleLlmClient(factory(), "http://127.0.0.1:" + http.getAddress().getPort() + "/v1",
                    "test-key", "gpt-4o-mini", "", 20, 6000);

            assertEquals("ok", client.completeJson("s", "u"));
            assertTrue(seen.get().contains("\"max_tokens\":6000"), seen.get());
        } finally {
            http.stop(0);
        }
    }

    @Test
    void providerErrorsAndUnusableRepliesAreUnavailable() {
        Setup setup = client("gpt-4o-mini", "");
        setup.server().expect(requestTo(BASE_URL + "/chat/completions"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED));
        setup.server().expect(requestTo(BASE_URL + "/chat/completions"))
                .andRespond(withSuccess("{\"choices\":[]}", MediaType.APPLICATION_JSON));
        assertThrows(LlmUnavailableException.class, () -> setup.client().completeJson("s", "u"));
        assertThrows(LlmUnavailableException.class, () -> setup.client().completeJson("s", "u"));
        setup.server().verify();
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 503})
    void aBusyProviderFailsAfterExactlyOneRequestWithoutLeakingText(int status, CapturedOutput output) {
        Setup setup = client("gpt-4o-mini", "");
        setup.server().expect(once(), requestTo(BASE_URL + "/chat/completions"))
                .andRespond(withStatus(HttpStatus.valueOf(status)).body("private provider body")
                        .contentType(MediaType.TEXT_PLAIN));

        LlmUnavailableException failure = assertThrows(LlmUnavailableException.class,
                () -> setup.client().completeJson("private system prompt", "private learner essay"));
        assertEquals("LLM provider request failed (status " + status + ")", failure.getMessage());
        assertNull(failure.getCause());
        assertTrue(output.getAll().contains("status=" + status));
        assertFalse(output.getAll().contains("private provider body"));
        assertFalse(output.getAll().contains("private system prompt"));
        assertFalse(output.getAll().contains("private learner essay"));
        assertFalse(output.getAll().contains("test-key"));
        setup.server().verify();
    }

    private static final LlmClient.Budget RETRYING =
            new LlmClient.Budget(8000, 0, true);

    @Test
    void aBudgetThatRetriesAsksAgainWhenTheProviderIsBusyWithA503() {
        Setup setup = client("gpt-4o-mini", "");
        setup.server().expect(once(), requestTo(BASE_URL + "/chat/completions"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        setup.server().expect(once(), requestTo(BASE_URL + "/chat/completions"))
                .andRespond(withSuccess(reply("\"ok\""), MediaType.APPLICATION_JSON));

        assertEquals("ok", setup.client().completeJson("s", "u", RETRYING));
        setup.server().verify();
    }

    @Test
    void aBudgetThatRetriesGivesUpWhenTheRetryIsBusyToo() {
        Setup setup = client("gpt-4o-mini", "");
        setup.server().expect(ExpectedCount.times(2), requestTo(BASE_URL + "/chat/completions"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        LlmUnavailableException failure = assertThrows(LlmUnavailableException.class,
                () -> setup.client().completeJson("s", "u", RETRYING));
        assertEquals("LLM provider request failed (status 503)", failure.getMessage());
        setup.server().verify();
    }

    @Test
    void aBudgetThatDoesNotAskForTheRetryKeepsTheSingleRequestOfEveryOtherCall() {
        Setup setup = client("gpt-4o-mini", "");
        setup.server().expect(once(), requestTo(BASE_URL + "/chat/completions"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        assertThrows(LlmUnavailableException.class, () -> setup.client().completeJson("s", "u"));
        setup.server().verify();
    }

    @Test
    void aGoneQuotaIsNeverAskedAgainEvenByABudgetThatRetries() {
        Setup setup = client("gpt-4o-mini", "");
        setup.server().expect(once(), requestTo(BASE_URL + "/chat/completions"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));

        LlmUnavailableException failure = assertThrows(LlmUnavailableException.class,
                () -> setup.client().completeJson("s", "u", RETRYING));
        assertEquals("LLM provider request failed (status 429)", failure.getMessage());
        setup.server().verify();
    }

    @Test
    void errorsOtherThanBusyAreNotAskedAgain() {
        Setup setup = client("gemini-3.8-flash", "");
        setup.server().expect(requestTo(BASE_URL + "/chat/completions"))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST));

        LlmUnavailableException failure = assertThrows(LlmUnavailableException.class,
                () -> setup.client().completeJson("s", "u"));
        assertTrue(failure.getMessage().contains("400"));
        setup.server().verify();
    }

    @Test
    void aBrokenConnectionIsNotAskedAgain() {
        Setup setup = client("gpt-4o-mini", "");
        setup.server().expect(requestTo(BASE_URL + "/chat/completions"))
                .andRespond(withException(new IOException("connection reset")));

        assertThrows(LlmUnavailableException.class, () -> setup.client().completeJson("s", "u"));
        setup.server().verify();
    }

    @Test
    void aNetworkTimeoutFailsAfterExactlyOneRequestWithoutLeakingText(CapturedOutput output) {
        Setup setup = client("gpt-4o-mini", "");
        setup.server().expect(once(), requestTo(BASE_URL + "/chat/completions"))
                .andRespond(withException(new SocketTimeoutException("private network failure details")));

        LlmUnavailableException failure = assertThrows(LlmUnavailableException.class,
                () -> setup.client().completeJson("private system prompt", "private learner essay"));
        assertEquals("LLM provider request failed (status null)", failure.getMessage());
        assertNull(failure.getCause());
        assertFalse(output.getAll().contains("private network failure details"));
        assertFalse(output.getAll().contains("private system prompt"));
        assertFalse(output.getAll().contains("private learner essay"));
        assertFalse(output.getAll().contains("test-key"));
        setup.server().verify();
    }

    @Test
    void anUnconfiguredClientNeverCallsOut() {
        var client = new OpenAiCompatibleLlmClient(factory(), "", "", "", "", 20, MAX_TOKENS);
        assertFalse(client.configured());
        assertThrows(LlmUnavailableException.class, () -> client.completeJson("s", "u"));
        assertFalse(new OpenAiCompatibleLlmClient(factory(), BASE_URL, "", "m", "", 20, MAX_TOKENS).configured());
    }

    @Test
    void everyCallLogsTheModelTheTaskTheTimeAndTheTokensButNotWhatWasSaid(CapturedOutput output) {
        Setup setup = client("deepseek-chat", "");
        String answer = "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"{}\"}}],"
                + "\"usage\":{\"prompt_tokens\":1200,\"completion_tokens\":340,\"completion_tokens_details\":{\"reasoning_tokens\":25}}}";
        setup.server().expect(requestTo(BASE_URL + "/chat/completions"))
                .andRespond(withSuccess(answer, MediaType.APPLICATION_JSON));
        org.slf4j.MDC.put("llmTask", "FC");
        org.slf4j.MDC.put("submissionId", "sub-1");
        try {
            setup.client().completeJson("private system prompt", "private learner words");
        } finally {
            org.slf4j.MDC.clear();
        }

        assertTrue(output.getAll().contains("LLM call: model=deepseek-chat, task=FC, submissionId=sub-1, millis="), output.getAll());
        assertTrue(output.getAll().contains("promptTokens=1200, completionTokens=340, reasoningTokens=25, finishReason=stop"), output.getAll());
        assertFalse(output.getAll().contains("private system prompt"));
        assertFalse(output.getAll().contains("private learner words"));
    }

    @Test
    void aProviderThatReportsNoUsageStillLogsTheTime(CapturedOutput output) {
        Setup setup = client("gpt-4o-mini", "");
        setup.server().expect(requestTo(BASE_URL + "/chat/completions"))
                .andRespond(withSuccess(reply("\"x\""), MediaType.APPLICATION_JSON));

        setup.client().completeJson("s", "u");

        assertTrue(output.getAll().contains("LLM call: model=gpt-4o-mini, task=-, submissionId=-, millis="), output.getAll());
        assertTrue(output.getAll().contains("promptTokens=-, completionTokens=-, reasoningTokens=-, finishReason=-"), output.getAll());
    }

    @Test
    void aFailedCallLogsHowLongTheProviderTookBeforeItFailed(CapturedOutput output) {
        Setup setup = client("deepseek-chat", "");
        setup.server().expect(requestTo(BASE_URL + "/chat/completions"))
                .andRespond(withException(new SocketTimeoutException("private network failure details")));
        org.slf4j.MDC.put("llmTask", "SYNTHESIS");
        try {
            assertThrows(LlmUnavailableException.class, () -> setup.client().completeJson("s", "u"));
        } finally {
            org.slf4j.MDC.clear();
        }

        assertTrue(output.getAll().contains("LLM call failed: model=deepseek-chat, task=SYNTHESIS, submissionId=-, millis="), output.getAll());
        assertTrue(output.getAll().contains("reason=TIMEOUT"), output.getAll());
        assertFalse(output.getAll().contains("private network failure details"));
    }

}
