package com.scheduler.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.scheduler.dto.QueuePayload;
import com.scheduler.model.JobPriority;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;

@Service
@Slf4j
public class RedisQueueService {

    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    private static final String QUEUE_HIGH = "jobs:high";
    private static final String QUEUE_MEDIUM = "jobs:medium";
    private static final String QUEUE_LOW = "jobs:low";

    public void pushJob(Long jobId, Long executionId, JobPriority priority) {
        String queueName = getQueueName(priority);
        try {
            QueuePayload payload = QueuePayload.builder()
                    .jobId(jobId)
                    .executionId(executionId)
                    .queueName(queueName)
                    .build();
            String jsonPayload = objectMapper.writeValueAsString(payload);
            stringRedisTemplate.opsForList().leftPush(queueName, jsonPayload);
            log.info("Pushed job {} (execution {}) to {}", jobId, executionId, queueName);
        } catch (Exception e) {
            log.error("Failed to push job {} to Redis queue", jobId, e);
            throw new RuntimeException("Redis push failed", e);
        }
    }

    public QueuePayload popJob(long timeoutSeconds) {
        try {
            return stringRedisTemplate.execute((RedisCallback<QueuePayload>) connection -> {
                byte[][] keys = new byte[][]{
                        QUEUE_HIGH.getBytes(),
                        QUEUE_MEDIUM.getBytes(),
                        QUEUE_LOW.getBytes()
                };
                
                // bRPop blocks until a value is popped or timeout is reached.
                // It returns a list of two elements: [queueName, poppedValue]
                List<byte[]> result = connection.listCommands().bRPop((int) timeoutSeconds, keys);
                
                if (result != null && result.size() == 2) {
                    try {
                        String queue = new String(result.get(0));
                        String json = new String(result.get(1));
                        QueuePayload payload = objectMapper.readValue(json, QueuePayload.class);
                        payload.setQueueName(queue);
                        return payload;
                    } catch (Exception e) {
                        log.error("Failed to parse enqueued job payload", e);
                    }
                }
                return null;
            });
        } catch (Exception e) {
            log.error("Error popping job from Redis queues", e);
            return null;
        }
    }

    public Long getQueueLength(JobPriority priority) {
        String queueName = getQueueName(priority);
        return stringRedisTemplate.opsForList().size(queueName);
    }

    public void clearQueues() {
        stringRedisTemplate.delete(List.of(QUEUE_HIGH, QUEUE_MEDIUM, QUEUE_LOW));
        log.info("Cleared all Redis priority queues");
    }

    private String getQueueName(JobPriority priority) {
        return switch (Objects.requireNonNull(priority)) {
            case HIGH -> QUEUE_HIGH;
            case MEDIUM -> QUEUE_MEDIUM;
            case LOW -> QUEUE_LOW;
        };
    }
}
