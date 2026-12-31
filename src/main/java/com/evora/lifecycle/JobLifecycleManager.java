package com.evora.lifecycle;

import com.evora.domain.Job;
import com.evora.domain.JobStatus;
import com.evora.store.PostgresJobStore;

import java.util.Optional;
import java.util.UUID;

public class JobLifecycleManager {
    private final PostgresJobStore jobStore;

    public JobLifecycleManager(PostgresJobStore jobStore) {
        this.jobStore = jobStore;
    }

    public boolean complete(UUID jobId, String workerId, long leaseVersion) {
        Optional<Job> completed = jobStore.completeJob(jobId, workerId, leaseVersion);
        return completed.isPresent();
    }

    public Optional<JobStatus> fail(UUID jobId, String workerId, long leaseVersion, String error) {
        return jobStore.failJob(jobId, workerId, leaseVersion, error);
    }

    public boolean cancel(UUID jobId, String reason) {
        return jobStore.cancelJob(jobId, reason);
    }
}
