package com.ieltspath.grading.infrastructure.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ieltspath.grading.application.speaking.exception.SpeechUnavailableException;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The parts of the client that need no network: configuration and the checks made before anything is sent. */
class AzureSpeechClientTest {
    private static AzureSpeechClient client(String key, String region) {
        return new AzureSpeechClient(new AzureSpeechSettings(key, region, "en-US", 30, 2), new ObjectMapper());
    }

    private static byte[] wav(int sampleRate) {
        int data = 3200;
        ByteBuffer buffer = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put("RIFF".getBytes()).putInt(36 + data).put("WAVE".getBytes());
        buffer.put("fmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) 1).putInt(sampleRate)
                .putInt(sampleRate * 2).putShort((short) 2).putShort((short) 16);
        buffer.put("data".getBytes()).putInt(data);
        return buffer.array();
    }

    @Test
    void isAvailableOnlyWithBothAKeyAndARegion() {
        assertTrue(client("a-key", "eastasia").available());
        assertFalse(client("", "eastasia").available());
        assertFalse(client("a-key", "").available());
        assertFalse(client("", "").available());
    }

    @Test
    void refusesToWorkWhenNotConfiguredAndSaysItWillNotPass() {
        SpeechUnavailableException failure = assertThrows(SpeechUnavailableException.class,
                () -> client("", "").analyze(wav(16000), "en-US"));

        assertEquals("SPEECH_NOT_CONFIGURED", failure.getMessage());
        assertFalse(failure.isRetryable());
    }

    @Test
    void refusesAnUnsuitableRecordingBeforeSendingAnything() {
        // The key is a made-up one: if the client tried the network, the failure would not be this one.
        SpeechUnavailableException failure = assertThrows(SpeechUnavailableException.class,
                () -> client("a-key", "eastasia").analyze(wav(44100), "en-US"));

        assertEquals("RECORDING_FORMAT_UNSUPPORTED", failure.getMessage());
        assertFalse(failure.isRetryable());
    }

    @Test
    void aRequestRefusedAsOneTooManyIsSentAgainUntilItIsAccepted() {
        var sent = new AtomicInteger();

        String result = AzureSpeechClient.whenAccepted(() -> {
            if (sent.incrementAndGet() < 3) throw new AzureSpeechClient.TooManyRequestsException();
            return "heard";
        }, List.of(Duration.ZERO, Duration.ZERO));

        assertEquals("heard", result);
        assertEquals(3, sent.get());
    }

    @Test
    void aRequestThatStaysRefusedFailsAsRetryableAfterTheLastWait() {
        var sent = new AtomicInteger();

        SpeechUnavailableException failure = assertThrows(SpeechUnavailableException.class,
                () -> AzureSpeechClient.whenAccepted(() -> {
                    sent.incrementAndGet();
                    throw new AzureSpeechClient.TooManyRequestsException();
                }, List.of(Duration.ZERO, Duration.ZERO)));

        assertEquals("SPEECH_UNAVAILABLE_TooManyRequests", failure.getMessage());
        assertTrue(failure.isRetryable());
        assertEquals(3, sent.get());
    }

    @Test
    void anyOtherFailureIsNotSentAgain() {
        var sent = new AtomicInteger();

        assertThrows(SpeechUnavailableException.class, () -> AzureSpeechClient.whenAccepted(() -> {
            sent.incrementAndGet();
            throw new SpeechUnavailableException("SPEECH_TIMEOUT", true);
        }, List.of(Duration.ZERO)));

        assertEquals(1, sent.get());
    }

    @Test
    void settingsReportWhetherTheyAreConfigured() {
        assertTrue(new AzureSpeechSettings("k", "r", "en-GB", 30, 1).configured());
        assertFalse(new AzureSpeechSettings("", "", "en-GB", 30, 1).configured());
    }
}
