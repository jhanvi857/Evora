package com.evora.lifecycle;

import com.evora.bus.EventBus;
import com.evora.domain.Job;
import com.evora.domain.JobStatus;
import com.evora.domain.events.JobCompletedEvent;
import com.evora.domain.events.JobFailedEvent;
import com.evora.store.PostgresJobStore;

import java.util.Optional;
import java.util.UUID;

public class JobLifecycleManager {
    private final PostgresJobStore jobStore;
    private final EventBus eventBus;

    public JobLifecycleManager(PostgresJobStore jobStore, EventBus eventBus) {
        this.jobStore = jobStore;
        this.eventBus = eventBus;
    }

    public boolean complete(UUID jobId, String workerId) {
        Optional<Job> completed = jobStore.completeJob(jobId, workerId);
        if (completed.isPresent() && eventBus != null) {
            eventBus.publish(new JobCompletedEvent(jobId, completed.get().getQueue()));
        }
        return completed.isPresent();
    }

    public Optional<JobStatus> fail(UUID jobId, String workerId, String error) {
        Optional<JobStatus> outcome = jobStore.failJob(jobId, workerId, error);
        if (outcome.isPresent() && outcome.get() == JobStatus.DLQ && eventBus != null) {
            jobStore.findById(jobId).ifPresent(job -> eventBus.publish(new JobFailedEvent(jobId, job.getQueue())));
        }
        return outcome;
    }

    public boolean cancel(UUID jobId, String reason) {
        return jobStore.cancelJob(jobId, reason);
    }
}
