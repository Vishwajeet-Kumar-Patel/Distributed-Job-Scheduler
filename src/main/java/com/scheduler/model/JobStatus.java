package com.scheduler.model;

public enum JobStatus {
    PENDING,
    QUEUED,
    RUNNING,
    SUCCESS,
    FAILED,
    FAILED_PERMANENTLY,
    RETRYING
}
