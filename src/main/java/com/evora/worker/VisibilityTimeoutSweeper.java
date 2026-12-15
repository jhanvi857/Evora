package com.evora.worker;

import com.evora.store.PostgresJobStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class VisibilityTimeoutSweeper implements Runnable {
    private static final Logger log = LoggerFactory.getLogger(VisibilityTimeoutSweeper.class);
    private static final int BATCH_LIMIT = 100;

    private final PostgresJobStore jobStore;

    public VisibilityTimeoutSweeper(PostgresJobStore jobStore) {
        this.jobStore = jobStore;
    }

    @Override
    public void run() {
        try {
            int swept = jobStore.sweepExpiredLocks(BATCH_LIMIT);
            if (swept > 0) {
                log.info("VisibilityTimeoutSweeper processed {} expired job(s)", swept);
            }
        } catch (Exception e) {
            log.error("Error in VisibilityTimeoutSweeper", e);
        }
    }
}
