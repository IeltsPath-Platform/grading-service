package com.ieltspath.grading.application.shared.exception;

/** Content could not give what a grading needs (rubric, error codes, knowledge points). */
public class ContentUnavailableException extends RuntimeException {
    public ContentUnavailableException() {
        super("Content is unavailable");
    }
}
