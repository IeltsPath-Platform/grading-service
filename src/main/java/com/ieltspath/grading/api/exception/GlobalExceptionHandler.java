package com.ieltspath.grading.api.exception;

import com.ieltspath.commonsecurity.error.VietnameseErrorMessages;
import com.ieltspath.events.messaging.DeadLetterReplayStoppedException;
import com.ieltspath.events.messaging.InvalidDeadLetterBatchException;
import com.ieltspath.events.messaging.UnknownDeadLetterQueueException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

@RestControllerAdvice
public class GlobalExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /** The client left before the response was written: there is nobody to answer. */
    @ExceptionHandler(AsyncRequestNotUsableException.class)
    void clientLeft(HttpServletRequest request) {
        log.debug("Client disconnected before response completed path={}", request.getRequestURI());
    }

    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    ResponseEntity<ErrorResponse> notFound(HttpServletRequest request) {
        return error(HttpStatus.NOT_FOUND, "Không tìm thấy nội dung được yêu cầu.", request, null);
    }

    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<ErrorResponse> forbidden(HttpServletRequest request) {
        return error(HttpStatus.FORBIDDEN, "Bạn không được phép thực hiện thao tác này.", request, null);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<ErrorResponse> typeMismatch(MethodArgumentTypeMismatchException exception, HttpServletRequest request) {
        return error(HttpStatus.BAD_REQUEST, "Giá trị gửi lên không hợp lệ. Vui lòng kiểm tra lại.", request,
                Map.of("parameter", exception.getName()));
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    ResponseEntity<ErrorResponse> missingParameter(MissingServletRequestParameterException exception,
                                                   HttpServletRequest request) {
        return error(HttpStatus.BAD_REQUEST, "Thiếu thông tin bắt buộc trong yêu cầu. Vui lòng kiểm tra lại.", request,
                Map.of("parameter", exception.getParameterName()));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<ErrorResponse> methodNotAllowed(HttpServletRequest request) {
        return error(HttpStatus.METHOD_NOT_ALLOWED, "Thao tác này không được hỗ trợ.", request, null);
    }

    @ExceptionHandler(UnknownDeadLetterQueueException.class)
    ResponseEntity<ErrorResponse> unknownDeadLetterQueue(HttpServletRequest request) {
        return error(HttpStatus.NOT_FOUND, "Không tìm thấy hàng đợi lỗi này.", request,
                Map.of("code", "UNKNOWN_DEAD_LETTER_QUEUE"));
    }

    @ExceptionHandler(InvalidDeadLetterBatchException.class)
    ResponseEntity<ErrorResponse> invalidDeadLetterBatch(HttpServletRequest request) {
        return error(HttpStatus.BAD_REQUEST, "Số tin mỗi lượt phải từ 1 đến 500.", request,
                Map.of("code", "INVALID_DEAD_LETTER_BATCH"));
    }

    @ExceptionHandler(DeadLetterReplayStoppedException.class)
    ResponseEntity<ErrorResponse> deadLetterReplayStopped(DeadLetterReplayStoppedException exception,
                                                          HttpServletRequest request) {
        log.error("Dead-letter replay stopped part way", exception);
        Map<String, String> details = new LinkedHashMap<>();
        details.put("code", "DEAD_LETTER_REPLAY_STOPPED");
        details.put("moved", String.valueOf(exception.moved()));
        if (exception.remaining() != null) details.put("remaining", String.valueOf(exception.remaining()));
        return error(HttpStatus.SERVICE_UNAVAILABLE, "Chạy lại bị dừng giữa chừng: đã gửi lại " + exception.moved()
                + " tin. Hãy kiểm tra RabbitMQ rồi chạy lại phần còn lại.", request, details);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ErrorResponse> unexpected(Exception exception, HttpServletRequest request) {
        log.error("Unexpected grading error correlationId={} path={}", request.getHeader("X-Correlation-Id"),
                request.getRequestURI(), exception);
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "Hệ thống gặp lỗi không xác định. Vui lòng thử lại sau.", request,
                null);
    }

    private static ResponseEntity<ErrorResponse> error(HttpStatus status, String message, HttpServletRequest request,
                                                       Map<String, String> details) {
        // Safety net required for every service: a message without Vietnamese letters never reaches the client.
        String userFacing = VietnameseErrorMessages.userFacing(status.value(), message);
        return ResponseEntity.status(status).body(new ErrorResponse(LocalDateTime.now(), status.value(),
                status.getReasonPhrase(), userFacing, request.getRequestURI(), details));
    }
}
