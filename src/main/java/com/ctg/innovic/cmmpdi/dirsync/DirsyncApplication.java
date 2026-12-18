package com.ctg.innovic.cmmpdi.dirsync;

import com.ctg.innovic.cmmpdi.dirsync.utils.LogUtils;
import com.ctg.innovic.cmmpdi.dirsync.utils.SingleInstanceLock;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.ComponentScan;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Properties;

/**
 * Main entry point for the CMMP-DI Directory Sync CLI batch application.
 *
 * <p>Execution lifecycle:
 * <ol>
 *   <li>Prints the JAR build timestamp from {@code /META-INF/build-info.properties}.</li>
 *   <li>Acquires a non-blocking OS file lock ({@link SingleInstanceLock}) so overlapping
 *       crontab intervals skip cleanly if a previous run is still active.</li>
 *   <li>Bootstraps Spring Boot, which invokes the {@code ApplicationRunner} bean matching
 *       the supplied CLI flag ({@code --full-user}, {@code --full-group}, {@code --delta},
 *       {@code --wgd}, or {@code --export}).</li>
 *   <li>Releases the OS file lock automatically when the JVM exits the try-with-resources block.</li>
 * </ol>
 */
@SpringBootApplication(exclude = {
	org.springframework.boot.ldap.autoconfigure.LdapAutoConfiguration.class
})
@ComponentScan({"com.ctg.innovic.cmmpdi.dirsync"})
public class DirsyncApplication {

	private static final Logger logger = LogManager.getLogger(DirsyncApplication.class);

	private static final DateTimeFormatter FMT =
			DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z").withZone(ZoneId.systemDefault());

	public static void main(String[] args) {

		// Disable LDAP Endpoint Identification / SAN verification
		//System.setProperty("com.sun.jndi.ldap.object.disableEndpointIdentification", "true");

		long appStartMs = System.currentTimeMillis();
		String buildTime = readBuildTime();
		System.out.println("JAR Build Time: " + buildTime);
		logger.info("Starting dirsync application (buildTime='{}', pid={})",
				LogUtils.sanitize(buildTime), ProcessHandle.current().pid());

		/*
		 * Step 1: Single-instance guard for crontab execution.
		 * If a previous instance is still running (holding the OS file lock), skip this interval cleanly
		 * BEFORE bootstrapping Spring Boot or opening LDAP connection pools.
		 */
		SingleInstanceLock instanceLock = null;
		if (SingleInstanceLock.isLockEnabled(args)) {
			Path lockPath = SingleInstanceLock.resolveLockFilePath(args);
			logger.debug("Attempting to acquire single-instance lock at '{}'", LogUtils.sanitize(lockPath));
			try {
				instanceLock = SingleInstanceLock.tryAcquire(lockPath);
				if (instanceLock == null) {
					String holder = SingleInstanceLock.readHolderInfo(lockPath);
					logger.warn("Previous dirsync instance is still running (lock='{}', holder=[{}]); skipping this run.",
							LogUtils.sanitize(lockPath), LogUtils.sanitize(holder));
					return;
				}
				logger.info("Acquired single-instance lock at '{}'", LogUtils.sanitize(instanceLock.getLockPath()));
			} catch (IOException e) {
				logger.error("Failed to acquire single-instance lock at '{}': {}",
						LogUtils.sanitize(lockPath), e.getMessage(), e);
				return;
			}
		} else {
			logger.info("Single-instance lock is disabled (sync.lock.enabled=false)");
		}

		/*
		 * Step 2: Bootstrap Spring Boot and dispatch to the matching ApplicationRunner
		 * under package com.ctg.innovic.cmmpdi.dirsync.runner.
		 */
		try (SingleInstanceLock ignored = instanceLock) {
			logger.debug("Bootstrapping SpringApplication context...");
			SpringApplication application = new SpringApplication(DirsyncApplication.class);
			application.setBannerMode(Banner.Mode.OFF);
			application.run(args);
			logger.info("Completed dirsync application run in {} ms", System.currentTimeMillis() - appStartMs);
		}
	}

	private static String readBuildTime() {
		try (InputStream is = DirsyncApplication.class.getResourceAsStream("/META-INF/build-info.properties")) {
			if (is != null) {
				Properties props = new Properties();
				props.load(is);
				String raw = props.getProperty("build.time");
				if (raw != null && !raw.isBlank()) {
					return FMT.format(Instant.parse(raw));
				}
			}
		}
		catch (Exception ignored) {}

		return "local-dev";
	}
}
