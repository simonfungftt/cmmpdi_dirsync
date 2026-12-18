package com.ctg.innovic.cmmpdi.dirsync;

import com.ctg.innovic.cmmpdi.dirsync.utils.SingleInstanceLock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class SingleInstanceLockTests {

    @TempDir
    Path tempDir;

    @Test
    void secondAcquireReturnsNullWhileFirstLockIsHeldAndSucceedsAfterClose() throws Exception {
        Path lockFile = tempDir.resolve("dirsync.lock");

        try (SingleInstanceLock first = SingleInstanceLock.tryAcquire(lockFile)) {
            assertNotNull(first, "First instance should acquire lock");

            // Second attempt while first is still running must return null (skip)
            SingleInstanceLock second = SingleInstanceLock.tryAcquire(lockFile);
            assertNull(second, "Second instance should skip while first holds lock");

            String holderInfo = SingleInstanceLock.readHolderInfo(lockFile);
            assertTrue(holderInfo.contains("pid="), "Lock file should record holder PID");
        }

        // Once first instance exits and releases lock, next run should succeed
        try (SingleInstanceLock nextRun = SingleInstanceLock.tryAcquire(lockFile)) {
            assertNotNull(nextRun, "Next run should acquire lock after previous instance finished");
        }
    }

    @Test
    void parsesCliLockProperties() {
        assertTrue(SingleInstanceLock.isLockEnabled(new String[]{"--delta"}));
        assertFalse(SingleInstanceLock.isLockEnabled(new String[]{"--delta", "--sync.lock.enabled=false"}));
        assertEquals(
                Path.of("/tmp/delta.lock"),
                SingleInstanceLock.resolveLockFilePath(new String[]{"--sync.lock.file=/tmp/delta.lock"})
        );
    }
}
