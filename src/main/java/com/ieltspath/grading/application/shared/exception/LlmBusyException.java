package com.ieltspath.grading.application.shared.exception;

/** The call was refused before it reached the model, because too many calls were already running. */
public class LlmBusyException extends RuntimeException {
    public LlmBusyException() {
        super("Too many LLM calls are running");
    }
}
