package com.ieltspath.grading.application.speaking.exception;

/** A Speaking grading that ends without a grade for a reason the requester is told as a code. */
public class SpeakingGradingException extends RuntimeException {
    private final String code;

    public SpeakingGradingException(String code) {
        super(code);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}
