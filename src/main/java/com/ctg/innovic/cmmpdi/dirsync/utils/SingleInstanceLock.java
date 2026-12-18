package com.ctg.innovic.cmmpdi.dirsync.utils;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Properties;

/**
 * OS-level non-blocking file lock ({@link FileChannel#tryLock()}) ensuring that
 * overlapping crontab invocations skip cleanly when a previous instance is still running.
 *
 * <p>Because the lock is held by the OS kernel on the open file descriptor, it is
 * automatically released if the JVM crashes or is killed ({@code kill -9}), preventing
 * stale lock files from blocking future scheduled runs.
 *
 * <p>Configurable via CLI args, JVM system properties, or {@code application.properties}:
 * <ul>
 *   <li>{@code sync.lock.enabled} (default: {@code true})</li>
 *   <li>{@code sync.lock.file} (default: {@code dirsync.lock})</li>
 * </ul>
 */
public final class SingleInstanceLock implements AutoCloseable {

    private static final Logger logger = LogManager.getLogger(SingleInstanceLock.class);

    public static final String PROP_LOCK_ENABLED = "sync.lock.enabled";
    public static final String PROP_LOCK_FILE = "sync.lock.file";
    public static final String DEFAULT_LOCK_FILE = "dirsync.lock";

    private final Path lockPath;
    private final FileChannel channel;
    private final FileLock lock;

    private SingleInstanceLock(Path lockPath, FileChannel channel, FileLock lock) {
        this.lockPath = lockPath;
        this.channel = channel;
        this.lock = lock;
    }

    /**
     * Attempts to acquire an exclusive, non-blocking OS lock on {@code lockPath}.
     *
     * @param lockPath path to the lock file
     * @return an active {@link SingleInstanceLock} if acquired, or {@code null} if another instance holds it
     * @throws IOException if the lock file or its parent directory cannot be opened/created
     */
    public static SingleInstanceLock tryAcquire(Path lockPath) throws IOException {
        Path normalized = lockPath.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        FileChannel channel = FileChannel.open(
                normalized,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE
        );

        try {
            FileLock lock = channel.tryLock();
            if (lock == null) {
                channel.close();
                return null;
            }

            // Record PID and start timestamp for operator visibility
            String metadata = "pid=" + ProcessHandle.current().pid()
                    + "\nstartedAt=" + Instant.now() + "\n";
            channel.truncate(0);
            channel.position(0);
            channel.write(ByteBuffer.wrap(metadata.getBytes(StandardCharsets.UTF_8)));
            channel.force(true);

            return new SingleInstanceLock(normalized, channel, lock);
        } catch (OverlappingFileLockException e) {
            try {
                channel.close();
            } catch (IOException ignored) {
                // ignore close error on lock contention
            }
            return null;
        } catch (IOException | RuntimeException e) {
            try {
                channel.close();
            } catch (IOException ignored) {
                // ignore close error on failure
            }
            throw e;
        }
    }

    /**
     * Reads lock configuration from CLI args (highest precedence), JVM system properties,
     * local {@code application.properties}, or defaults.
     */
    public static boolean isLockEnabled(String[] args) {
        String value = resolveProperty(PROP_LOCK_ENABLED, args, "true");
        return Boolean.parseBoolean(value.trim());
    }

    /**
     * Resolves the lock file path from CLI args, JVM system properties,
     * local {@code application.properties}, or default ({@value #DEFAULT_LOCK_FILE}).
     */
    public static Path resolveLockFilePath(String[] args) {
        String value = resolveProperty(PROP_LOCK_FILE, args, DEFAULT_LOCK_FILE);
        return Paths.get(value.isBlank() ? DEFAULT_LOCK_FILE : value.trim());
    }

    /**
     * Best-effort read of the lock file contents (e.g., holder PID and start time) for logging.
     */
    public static String readHolderInfo(Path lockPath) {
        try {
            if (Files.exists(lockPath)) {
                String content = Files.readString(lockPath, StandardCharsets.UTF_8).trim();
                if (!content.isEmpty()) {
                    return content.replace("\n", ", ").replace("\r", "");
                }
            }
        } catch (Exception ignored) {
            // best effort only
        }
        return "unknown";
    }

    private static String resolveProperty(String key, String[] args, String defaultValue) {
        // 1. CLI args: --key=value
        if (args != null) {
            String prefix = "--" + key + "=";
            for (String arg : args) {
                if (arg != null && arg.startsWith(prefix)) {
                    return arg.substring(prefix.length());
                }
            }
        }

        // 2. JVM system property: -Dkey=value
        String sysProp = System.getProperty(key);
        if (sysProp != null) {
            return sysProp;
        }

        // 3. External/classpath application.properties
        String[] candidates = {"config/application.properties", "application.properties"};
        for (String candidate : candidates) {
            Path p = Paths.get(candidate);
            if (Files.isRegularFile(p)) {
                try (InputStream in = Files.newInputStream(p)) {
                    Properties props = new Properties();
                    props.load(in);
                    String val = props.getProperty(key);
                    if (val != null) {
                        return val;
                    }
                } catch (IOException ignored) {
                    // fall through to next candidate
                }
            }
        }

        try (InputStream in = SingleInstanceLock.class.getResourceAsStream("/application.properties")) {
            if (in != null) {
                Properties props = new Properties();
                props.load(in);
                String val = props.getProperty(key);
                if (val != null) {
                    return val;
                }
            }
        } catch (IOException ignored) {
            // fall through to default
        }

        return defaultValue;
    }

    public Path getLockPath() {
        return lockPath;
    }

    @Override
    public void close() {
        // Release the OS file lock and close the underlying channel.
        // We intentionally keep the lock file itself on disk to avoid the POSIX unlink race condition
        // where another process opens an unlinked inode concurrently.
        try {
            if (lock != null && lock.isValid()) {
                lock.release();
                logger.debug("Released single-instance lock on '{}'", LogUtils.sanitize(lockPath));
            }
        } catch (IOException e) {
            logger.warn("Failed to release lock on '{}': {}", LogUtils.sanitize(lockPath), e.getMessage());
        } finally {
            try {
                if (channel != null && channel.isOpen()) {
                    channel.close();
                }
            } catch (IOException e) {
                logger.warn("Failed to close lock channel '{}': {}", LogUtils.sanitize(lockPath), e.getMessage());
            }
        }
    }
}
