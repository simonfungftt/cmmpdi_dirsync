package com.ctg.innovic.cmmpdi.dirsync.utils;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;

/**
 * Persists and loads the delta-sync watermark timestamp from a local state file
 * (defaults to {@code data_sync_state.txt}).
 */
@Service
public class DataSyncManager {

    private static final Logger logger = LogManager.getLogger(DataSyncManager.class);

    private static final Instant DEFAULT_INITIAL_START = Instant.parse("2026-01-01T00:00:00Z");
    private static final String LOG_INSTANT_FORMAT = "yyyy-MM-dd'T'HH:mm:ss";

    private final Path stateFile;

    public DataSyncManager(
            @Value("${sync.delta.state-file:data_sync_state.txt}") String stateFilePath) {
        this.stateFile = Paths.get(stateFilePath);
    }

    /**
     * Reads the last persisted sync timestamp from the local state file and subtracts a
     * 2-minute safety overlap window to account for AD replication and clock skew.
     */
    public Instant getLastSyncTime() {

        if (!Files.exists(stateFile)) {
            logger.info("Delta sync state file '{}' not found; using default start {}",
                    LogUtils.sanitize(stateFile), DEFAULT_INITIAL_START);
            return DEFAULT_INITIAL_START;
        }

        try {
            String content = Files.readString(stateFile, StandardCharsets.UTF_8).trim();
            Instant saved = Instant.parse(content);
            Instant queryCutoff = saved.minus(2, ChronoUnit.MINUTES);
            logger.debug("Loaded delta sync watermark {} from '{}' (query cutoff with 2m overlap: {})",
                    saved, LogUtils.sanitize(stateFile), queryCutoff);
            return queryCutoff;
        } catch (Exception e) {
            logger.error("Could not read state file '{}', using default start: {}",
                    LogUtils.sanitize(stateFile), e.getMessage());
            return DEFAULT_INITIAL_START;
        }
    }

    /**
     * Persists the given sync timestamp (ISO-8601 UTC) to the local state file.
     */
    public void saveLastSyncTime(Instant timestamp) {

        try {
            Path parent = stateFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(
                    stateFile,
                    timestamp.toString(),
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING
            );
            logger.info("Saved delta sync timestamp {} to '{}'", timestamp, LogUtils.sanitize(stateFile));
        } catch (IOException e) {
            throw new IllegalStateException("Failed to persist sync timestamp to " + stateFile, e);
        }
    }

    public Path getStateFile() {
        return stateFile;
    }

    public static String getLogFormat(Instant timestamp) {

        DateTimeFormatter formatter = DateTimeFormatter
                .ofPattern(LOG_INSTANT_FORMAT)
                .withZone(ZoneOffset.of("+08:00"));

        return formatter.format(timestamp);
    }

}