package com.ieltspath.grading.infrastructure.client;

import com.ieltspath.commonllm.ChatReply;
import com.ieltspath.commonllm.ChatRequest;
import com.ieltspath.commonllm.LlmCallException;
import com.ieltspath.commonllm.LlmChatClient;
import com.ieltspath.commonllm.LlmClientFactory;
import com.ieltspath.commonllm.LlmEndpoint;
import com.ieltspath.grading.application.shared.exception.LlmBusyException;
import com.ieltspath.grading.application.shared.exception.LlmUnavailableException;
import com.ieltspath.grading.application.shared.port.LlmClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * The model that grades, reached through the shared {@code common-llm} client, which owns the request format, the rules per
 * model family and the metrics. This adapter adds what grading needs: its own failures, and one log line per call. No request
 * or response text is ever logged.
 */
@Component
public class OpenAiCompatibleLlmClient implements LlmClient {
    static final String SERVICE = "grading-service";
    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleLlmClient.class);
    private static final String PURPOSE = "grading";
    private static final String HTTP_FAILURE = "HTTP_";

    private final LlmChatClient chat;
    private final boolean configured;
    private final String model;

    @Autowired
    public OpenAiCompatibleLlmClient(LlmClientFactory factory,
                                     @Value("${grading.llm.base-url:}") String baseUrl,
                                     @Value("${grading.llm.api-key:}") String apiKey,
                                     @Value("${grading.llm.model:}") String model,
                                     @Value("${grading.llm.reasoning-effort:}") String reasoningEffort,
                                     @Value("${grading.llm.timeout-seconds:45}") int timeoutSeconds,
                                     @Value("${grading.llm.max-tokens:8192}") int maxTokens) {
        this(factory.create(new LlmEndpoint(baseUrl, apiKey, model, reasoningEffort, Duration.ofSeconds(timeoutSeconds),
                maxTokens), SERVICE), !baseUrl.isBlank() && !apiKey.isBlank() && !model.isBlank(), model);
    }

    OpenAiCompatibleLlmClient(LlmChatClient chat, boolean configured, String model) {
        this.chat = chat;
        this.configured = configured;
        this.model = model;
    }

    @Override
    public boolean configured() {
        return configured;
    }

    /**
     * Essay grading uses this. A template-v2 grade of a 200-word Task 1 already takes 4,200 to 4,700 output tokens, so a
     * smaller fixed budget cut the JSON off and the grade failed as INVALID_GRADE.
     */
    @Override
    public String completeJson(String systemPrompt, String userPrompt) {
        return complete(new ChatRequest(PURPOSE, systemPrompt, userPrompt, true, null));
    }

    /** A {@code timeoutSeconds} of 0 keeps the client's own read timeout. */
    @Override
    public String completeJson(String systemPrompt, String userPrompt, Budget budget) {
        return complete(new ChatRequest(PURPOSE, systemPrompt, userPrompt, true, budget.maxTokens(),
                budget.timeoutSeconds() > 0 ? Duration.ofSeconds(budget.timeoutSeconds()) : null, budget.retryTransient()));
    }

    private String complete(ChatRequest request) {
        if (!configured) throw new LlmUnavailableException(null);
        long begun = System.nanoTime();
        try {
            ChatReply reply = chat.chat(request);
            logCall(reply, millisSince(begun));
            return reply.content();
        } catch (LlmCallException failure) {
            // How long the provider took before it failed or timed out; the shared client logs what it answered.
            log.info("LLM call failed: model={}, task={}, submissionId={}, millis={}, reason={}", model, mdc("llmTask"),
                    mdc("submissionId"), millisSince(begun), failure.code());
            if ("bulkhead-full".equals(failure.reason())) throw new LlmBusyException();
            throw new LlmUnavailableException(status(failure.code()));
        }
    }

    /**
     * One line per call: how long the provider took to answer and how much it read and wrote. Time follows the tokens
     * written, so the numbers show whether a slow answer is a long answer or a slow model. It names the work (task) and the
     * submission the thread is on, and carries nothing the learner said.
     */
    private void logCall(ChatReply reply, long millis) {
        log.info("LLM call: model={}, task={}, submissionId={}, millis={}, promptTokens={}, completionTokens={}, reasoningTokens={}, finishReason={}",
                model, mdc("llmTask"), mdc("submissionId"), millis, orDash(reply.inputTokens()),
                orDash(reply.outputTokens()), orDash(reply.reasoningTokens()), orDash(reply.finishReason()));
    }

    private static Integer status(String code) {
        return code.startsWith(HTTP_FAILURE) ? Integer.valueOf(code.substring(HTTP_FAILURE.length())) : null;
    }

    private static Object orDash(Object value) {
        return value == null ? "-" : value;
    }

    private static String mdc(String key) {
        return (String) orDash(MDC.get(key));
    }

    private static long millisSince(long begunNanos) {
        return (System.nanoTime() - begunNanos) / 1_000_000;
    }
}
