package com.evora.handler;

import com.evora.bus.EventBus;
import com.evora.command.SubmitJobCommand;
import com.evora.domain.Job;
import com.evora.domain.JobSubmitResult;
import com.evora.domain.events.JobSubmittedEvent;
import com.evora.store.PostgresJobStore;

public class SubmitJobCommandHandler {
    private final PostgresJobStore jobStore;
    private final EventBus eventBus;

    public SubmitJobCommandHandler(PostgresJobStore jobStore, EventBus eventBus) {
        this.jobStore = jobStore;
        this.eventBus = eventBus;
    }

    public JobSubmitResult handle(SubmitJobCommand cmd) {
        Job job = new Job(cmd);
        JobSubmitResult result = jobStore.insertJobIdempotent(job);
        if (!result.isAlreadyExists() && eventBus != null) {
            eventBus.publish(new JobSubmittedEvent(result.getJob()));
        }
        return result;
    }
}
