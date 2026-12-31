package com.evora.handler;

import com.evora.command.SubmitJobCommand;
import com.evora.domain.Job;
import com.evora.domain.JobSubmitResult;
import com.evora.store.PostgresJobStore;

public class SubmitJobCommandHandler {
    private final PostgresJobStore jobStore;

    public SubmitJobCommandHandler(PostgresJobStore jobStore) {
        this.jobStore = jobStore;
    }

    public JobSubmitResult handle(SubmitJobCommand cmd) {
        Job job = new Job(cmd);
        return jobStore.insertJobIdempotent(job);
    }
}
