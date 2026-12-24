package com.ieltspath.grading.application.shared.port;

import java.util.UUID;

/** Whether a learner has Premium now; false when Access does not answer, so the ordinary allowance applies. */
public interface PremiumLookup {
    boolean premium(UUID userId);
}
