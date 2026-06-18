package com.scheduler;

import org.junit.jupiter.api.*;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

import static org.junit.jupiter.api.Assertions.assertTrue;

public class SchedulerWorkflowIntegrationTest {

    private static PostgreSQLContainer<?> postgres;
    private static GenericContainer<?> redis;
    private static boolean dockerAvailable = false;

    @BeforeAll
    public static void checkDockerAndStart() {
        try {
            dockerAvailable = DockerClientFactory.instance().isDockerAvailable();
        } catch (Exception e) {
            dockerAvailable = false;
        }

        Assumptions.assumeTrue(dockerAvailable, "Docker daemon is not running. Skipping integration tests.");

        postgres = new PostgreSQLContainer<>("postgres:15-alpine")
                .withDatabaseName("scheduler")
                .withUsername("postgres")
                .withPassword("postgres");

        redis = new GenericContainer<>("redis:7-alpine")
                .withExposedPorts(6379);

        postgres.start();
        redis.start();
    }

    @AfterAll
    public static void stopContainers() {
        if (dockerAvailable) {
            if (postgres != null && postgres.isRunning()) {
                postgres.stop();
            }
            if (redis != null && redis.isRunning()) {
                redis.stop();
            }
        }
    }

    @Test
    public void testContainersAreRunning() {
        Assumptions.assumeTrue(dockerAvailable);
        assertTrue(postgres.isRunning(), "PostgreSQL container should be running");
        assertTrue(redis.isRunning(), "Redis container should be running");
    }
}
