package com.ctg.innovic.cmmpdi.dirsync;

import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.ComponentScan;

import java.io.InputStream;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Properties;

@SpringBootApplication(exclude = {
	org.springframework.boot.ldap.autoconfigure.LdapAutoConfiguration.class
})
@ComponentScan({"com.ctg.innovic.cmmpdi.dirsync"})
public class DirsyncApplication {

	private static final DateTimeFormatter FMT =
			DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z").withZone(ZoneId.systemDefault());

	public static void main(String[] args) {

		// Disable LDAP Endpoint Identification / SAN verification
		//System.setProperty("com.sun.jndi.ldap.object.disableEndpointIdentification", "true");

		System.out.println("JAR Build Time: " + readBuildTime());

		/*
		 * There are entry points under package
		 * com.ctg.innovic.cmmpdi.dirsync.runner and to be triggered by input arg
		 */

		SpringApplication application = new SpringApplication(DirsyncApplication.class);
		application.setBannerMode(Banner.Mode.OFF);
		application.run(args);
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
