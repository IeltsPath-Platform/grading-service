package com.ieltspath.grading.application.writing.usecase;

import com.ieltspath.events.grading.WritingGradingRequestedV1;
import com.ieltspath.grading.application.shared.port.DeletedUserStore;
import com.ieltspath.grading.application.writing.port.WritingGradingStore;
import org.springframework.stereotype.Service;

/**
 * Stores a request before its message is acknowledged. A request that arrives again is not graded again: if it is finished,
 * its result is published once more, because a requester that asks again has not seen it.
 */
@Service
public class AcceptWritingGradingUseCase {
    public enum Outcome { ACCEPTED, RESULT_SENT_AGAIN, ALREADY_WAITING, USER_DELETED }

    private final WritingGradingStore gradings;
    private final DeletedUserStore deletedUsers;

    public AcceptWritingGradingUseCase(WritingGradingStore gradings, DeletedUserStore deletedUsers) {
        this.gradings = gradings;
        this.deletedUsers = deletedUsers;
    }

    public Outcome execute(WritingGradingRequestedV1 request, String correlationId, String traceContext) {
        if (deletedUsers.isDeleted(request.data().userId())) return Outcome.USER_DELETED;
        if (gradings.accept(request, correlationId, traceContext)) return Outcome.ACCEPTED;
        return gradings.publishResultAgain(request.eventId()) ? Outcome.RESULT_SENT_AGAIN : Outcome.ALREADY_WAITING;
    }
}
