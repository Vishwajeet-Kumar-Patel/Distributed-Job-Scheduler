package com.scheduler.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Collections;

@Service
@Slf4j
public class RedisLockService {

    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    private static final String RELEASE_LOCK_LUA_SCRIPT =
            "if redis.call('get', KEYS[1]) == ARGV[1] then " +
            "    return redis.call('del', KEYS[1]) " +
            "else " +
            "    return 0 " +
            "end";

    private final DefaultRedisScript<Long> releaseScript;

    public RedisLockService() {
        this.releaseScript = new DefaultRedisScript<>();
        this.releaseScript.setScriptText(RELEASE_LOCK_LUA_SCRIPT);
        this.releaseScript.setResultType(Long.class);
    }

    public boolean acquireLock(String lockKey, String lockValue, long expireSeconds) {
        try {
            Boolean success = stringRedisTemplate.opsForValue().setIfAbsent(
                    lockKey, 
                    lockValue, 
                    Duration.ofSeconds(expireSeconds)
            );
            boolean acquired = Boolean.TRUE.equals(success);
            if (acquired) {
                log.debug("Acquired lock for key {} with value {}", lockKey, lockValue);
            }
            return acquired;
        } catch (Exception e) {
            log.error("Error acquiring lock for key {}", lockKey, e);
            return false;
        }
    }

    public boolean releaseLock(String lockKey, String lockValue) {
        try {
            Long result = stringRedisTemplate.execute(
                    releaseScript, 
                    Collections.singletonList(lockKey), 
                    lockValue
            );
            boolean released = result != null && result == 1L;
            if (released) {
                log.debug("Released lock for key {}", lockKey);
            } else {
                log.warn("Failed to release lock for key {}. Either lock expired or value mismatched.", lockKey);
            }
            return released;
        } catch (Exception e) {
            log.error("Error releasing lock for key {}", lockKey, e);
            return false;
        }
    }
}
