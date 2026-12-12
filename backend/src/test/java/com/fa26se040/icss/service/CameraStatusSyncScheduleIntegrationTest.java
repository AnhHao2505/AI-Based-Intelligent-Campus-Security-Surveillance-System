package com.fa26se040.icss.service;

import com.fa26se040.icss.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.scheduling.config.Task;
import org.springframework.scheduling.support.ScheduledMethodRunnable;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CameraStatusSyncScheduleIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private ScheduledTaskHolder scheduledTaskHolder;

    @Test
    void cameraStatusSyncUsesDeferredFixedDelayInTestProfile() {
        Task cameraSync = scheduledTaskHolder.getScheduledTasks().stream()
                .map(ScheduledTask::getTask)
                .filter(task -> task.getRunnable() instanceof ScheduledMethodRunnable runnable
                        && runnable.getTarget() instanceof CameraService
                        && runnable.getMethod().getName().equals("syncLiveOperationalStatuses"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("CameraService.syncLiveOperationalStatuses is not scheduled"));

        FixedDelayTask fixedDelay = assertInstanceOf(FixedDelayTask.class, cameraSync);
        Duration initialDelay = fixedDelay.getInitialDelayDuration();
        assertTrue(initialDelay.compareTo(Duration.ofHours(1)) >= 0,
                () -> "Camera status sync initial delay must be at least 1 hour, but was " + initialDelay);
    }
}
