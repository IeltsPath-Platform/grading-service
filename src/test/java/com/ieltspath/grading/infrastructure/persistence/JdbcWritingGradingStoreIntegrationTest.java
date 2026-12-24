package com.ieltspath.grading.infrastructure.persistence;

import com.ieltspath.events.grading.WritingGradingCompletedV1;
import com.ieltspath.grading.GradingIntegrationSupport;
import com.ieltspath.grading.application.writing.port.WritingGradingStore;
import com.ieltspath.grading.application.writing.port.WritingGradingStore.Claim;
import com.ieltspath.grading.infrastructure.scheduler.GradingRetentionJob;
import com.ieltspath.grading.infrastructure.scheduler.UserDeletionJobWorker;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(properties = {"spring.rabbitmq.username=guest", "spring.rabbitmq.password=guest",
        "grading.messaging.consumer-enabled=false", "grading.worker.enabled=false", "app.outbox.relay.enabled=false",
        "grading.user-deletion.poll-delay-ms=3600000"})
class JdbcWritingGradingStoreIntegrationTest extends GradingIntegrationSupport {
    private static final int MAX_ATTEMPTS = 4;
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 24);

    @Autowired WritingGradingStore store;
    @Autowired JdbcDeletedUserStore deletedUsers;
    @Autowired UserDeletionJobWorker deletionWorker;
    @Autowired GradingRetentionJob retention;

    @Test
    void aRequestIsStoredOnceAndReadBackAsItWasSent() {
        var request = request(UUID.randomUUID(), UUID.randomUUID(), true, "Trees – \"cool\" the air.");

        assertTrue(store.accept(request, "corr-1", "trace-1"));
        assertFalse(store.accept(request, "corr-2", null));

        Claim claim = claimDue(10).getFirst();
        assertEquals(request.data(), claim.request().data());
        assertEquals(request.eventId(), claim.requestId());
        assertEquals("corr-1", claim.correlationId());
        assertEquals(1, claim.attempt());
        assertNull(claim.quotaDay());
    }

    @Test
    void instancesClaimingAtTheSameMomentNeverShareAnEssay() throws Exception {
        for (int i = 0; i < 40; i++) accept(UUID.randomUUID(), false);
        List<UUID> claimed = new ArrayList<>();
        try (var instances = Executors.newFixedThreadPool(4)) {
            List<Callable<List<Claim>>> polls = new ArrayList<>();
            for (int i = 0; i < 8; i++) polls.add(() -> claimDue(5));
            for (var poll : instances.invokeAll(polls)) poll.get().forEach(claim -> claimed.add(claim.requestId()));
        }
        List<Claim> rest = claimDue(40);
        rest.forEach(claim -> claimed.add(claim.requestId()));

        assertEquals(40, claimed.size());
        assertEquals(40, new HashSet<>(claimed).size());
    }

    @Test
    void aGradingWaitsForItsNextAttempt() {
        accept(UUID.randomUUID(), false);
        Claim claim = claimDue(1).getFirst();
        Instant later = Instant.now().plusSeconds(60);

        store.retryAt(claim, "LLM_UNAVAILABLE", later);

        assertTrue(claimDue(1).isEmpty());
        assertEquals(2, store.claimDue(1, MAX_ATTEMPTS, later.plusSeconds(1), Instant.EPOCH).getFirst().attempt());
    }

    @Test
    void theAnswerOfAnInstanceThatLostItsClaimIsRefused() {
        accept(UUID.randomUUID(), false);
        Claim lost = claimDue(1).getFirst();
        Instant future = Instant.now().plusSeconds(60);
        Claim current = store.claimDue(1, MAX_ATTEMPTS, future, future).getFirst();

        assertFalse(store.finish(lost, result(lost, WritingGradingCompletedV1.GRADED)));
        store.retryAt(lost, "LLM_UNAVAILABLE", Instant.now());
        assertEquals(0, count("SELECT count(*) FROM outbox_events"));

        assertTrue(store.finish(current, result(current, WritingGradingCompletedV1.GRADED)));
        assertEquals(1, count("SELECT count(*) FROM outbox_events"));
    }

    @Test
    void aGradingWhoseLastAttemptNeverEndedIsHandedOverToBeFailed() {
        accept(UUID.randomUUID(), false);
        jdbc.update("UPDATE writing_gradings SET status = 'PROCESSING', attempts = 4, claimed_at = now() - interval '1 hour'");
        Instant now = Instant.now();

        assertTrue(store.claimDue(5, MAX_ATTEMPTS, now, now).isEmpty());
        Claim abandoned = store.claimAbandoned(5, MAX_ATTEMPTS, now, now.minusSeconds(300)).getFirst();

        assertTrue(store.finish(abandoned, result(abandoned, WritingGradingCompletedV1.FAILED)));
        assertTrue(store.claimAbandoned(5, MAX_ATTEMPTS, now, now).isEmpty());
    }

    @Test
    void theDailyAllowanceIsUsedOncePerEssayAndStopsAtTheLimit() {
        UUID user = UUID.randomUUID();
        for (int i = 0; i < 3; i++) accept(user, true);
        List<Claim> claims = claimDue(3);

        assertTrue(store.useDailyAllowance(claims.get(0), TODAY, 2));
        assertTrue(store.useDailyAllowance(claims.get(0), TODAY, 2), "the same essay asks again");
        assertTrue(store.useDailyAllowance(claims.get(1), TODAY, 2));
        assertFalse(store.useDailyAllowance(claims.get(2), TODAY, 2));

        assertEquals(2, used(user));
        assertEquals(2, count("SELECT count(*) FROM writing_gradings WHERE quota_day IS NOT NULL"));
        store.retryAt(claims.get(0), "LLM_UNAVAILABLE", Instant.now().minusSeconds(1));
        assertEquals(TODAY, claimDue(1).getFirst().quotaDay(), "the unit stays with the essay while it is tried again");
    }

    @Test
    void onlyAFailedGradingGivesItsAllowanceBack() {
        UUID user = UUID.randomUUID();
        accept(user, true);
        accept(user, true);
        List<Claim> claims = claimDue(2);
        claims.forEach(claim -> assertTrue(store.useDailyAllowance(claim, TODAY, 20)));

        store.finish(claims.get(0), result(claims.get(0), WritingGradingCompletedV1.GRADED));
        assertEquals(2, used(user));
        store.finish(claims.get(1), result(claims.get(1), WritingGradingCompletedV1.FAILED));
        assertEquals(1, used(user));
        assertFalse(store.finish(claims.get(1), result(claims.get(1), WritingGradingCompletedV1.FAILED)));
        assertEquals(1, used(user), "a second failure gives nothing back");
    }

    @Test
    void theSameResultIsPublishedAgainForARequestThatArrivesTwice() {
        accept(UUID.randomUUID(), false);
        Claim claim = claimDue(1).getFirst();
        assertFalse(store.publishResultAgain(claim.requestId()), "nothing to publish yet");
        store.finish(claim, result(claim, WritingGradingCompletedV1.GRADED));

        assertTrue(store.publishResultAgain(claim.requestId()));

        assertEquals(2, count("SELECT count(*) FROM outbox_events WHERE requester = 'learning'"));
        assertEquals(1, count("SELECT count(DISTINCT payload->>'event_id') FROM outbox_events"));
    }

    @Test
    void deletingAnAccountErasesTheEssaysGradesAndWaitingResults() {
        UUID deleted = UUID.randomUUID(), other = UUID.randomUUID();
        accept(deleted, true);
        accept(other, true);
        for (Claim claim : claimDue(2)) {
            store.useDailyAllowance(claim, TODAY, 20);
            store.finish(claim, result(claim, WritingGradingCompletedV1.GRADED));
        }
        UUID event = UUID.randomUUID();
        deletedUsers.recordDeletion(event, deleted, Instant.now());
        deletedUsers.recordDeletion(event, deleted, Instant.now());

        deletionWorker.processPending();

        assertTrue(deletedUsers.isDeleted(deleted));
        assertFalse(deletedUsers.isDeleted(other));
        for (String table : List.of("writing_gradings", "daily_usage", "outbox_events")) {
            assertEquals(other, jdbc.queryForObject("SELECT user_id FROM " + table, UUID.class), table);
        }
        assertEquals(1, count("SELECT count(*) FROM user_deletion_jobs WHERE status = 'DONE'"));
    }

    @Test
    void onlyGradingsFinishedLongAgoAreDeleted() {
        UUID user = UUID.randomUUID();
        for (int i = 0; i < 3; i++) accept(user, false);
        List<Claim> claims = claimDue(2);
        claims.forEach(claim -> store.finish(claim, result(claim, WritingGradingCompletedV1.GRADED)));
        jdbc.update("UPDATE writing_gradings SET completed_at = now() - interval '31 days' WHERE request_id = ?",
                claims.getFirst().requestId());
        jdbc.update("INSERT INTO daily_usage VALUES (?, CURRENT_DATE - 31, 1), (?, CURRENT_DATE, 1)", user, user);

        retention.purge();

        assertEquals(2, count("SELECT count(*) FROM writing_gradings"));
        assertEquals(1, count("SELECT count(*) FROM daily_usage"));
    }

    private void accept(UUID userId, boolean counts) {
        assertTrue(store.accept(request(UUID.randomUUID(), userId, counts, "An essay."), null, null));
    }

    /** A little ahead of now: the container's clock sets next_attempt_at and may run ahead of this one. */
    private List<Claim> claimDue(int limit) {
        return store.claimDue(limit, MAX_ATTEMPTS, Instant.now().plusSeconds(5), Instant.now().minusSeconds(300));
    }

    private int used(UUID userId) {
        return count("SELECT used FROM daily_usage WHERE user_id = '" + userId + "'");
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }

    private static WritingGradingCompletedV1 result(Claim claim, String status) {
        var data = claim.request().data();
        boolean graded = WritingGradingCompletedV1.GRADED.equals(status);
        return new WritingGradingCompletedV1(UUID.randomUUID(), WritingGradingCompletedV1.EVENT_TYPE, Instant.now(),
                WritingGradingCompletedV1.SOURCE, new WritingGradingCompletedV1.Data(claim.requestId(), data.requester(),
                data.subjectId(), data.groupId(), data.userId(), status, graded ? null : "LLM_UNAVAILABLE", null, null));
    }
}
