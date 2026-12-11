package com.ctg.innovic.cmmpdi.dirsync.utils;

import java.lang.StackWalker.StackFrame;
import java.util.Locale;
import java.util.Set;

public class LogUtils {

    private static final int MAX_LOG_VALUE_LENGTH = 256;

    private static final Set<String> SECRET_FIELDS = Set.of(
            "userpassword",
            "password"
    );

    private static final Set<String> CERT_FIELDS = Set.of(
            "gcert",
            "usercert",
            "usercert17",
            "usercert18",
            "usercertificate",
            "usersmimecertificate"
    );

    public static String getCurrentClassName() {
        return StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
                .getCallerClass()
                .getName();
    }


    public static String getCurrentMethodName() {
        return StackWalker.getInstance()
                .walk(frames -> frames
                        .skip(1) // Skip 'getCurrentMethodName' frame itself
                        .findFirst()
                        .map(StackFrame::getMethodName)
                        .orElse("unknown"));
    }

    /**
     * Sanitizes a value for safe logging by stripping CR/LF/tab and ISO control characters
     * (prevents CWE-117 log forging) and bounding length.
     */
    public static String sanitize(Object value) {
        if (value == null) {
            return "<null>";
        }
        String raw = value.toString();
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_LOG_VALUE_LENGTH));
        for (int i = 0; i < raw.length() && sb.length() < MAX_LOG_VALUE_LENGTH; i++) {
            char c = raw.charAt(i);
            if (c == '\r' || c == '\n' || c == '\t' || Character.isISOControl(c)) {
                sb.append(' ');
            } else {
                sb.append(c);
            }
        }
        if (raw.length() > MAX_LOG_VALUE_LENGTH) {
            sb.append("...");
        }
        return sb.toString();
    }

    /**
     * Redacts credentials and summarizes certificate blobs before logging attribute diffs.
     */
    public static String redactIfSensitive(String fieldName, String value) {
        if (fieldName != null) {
            String normalizedField = fieldName.toLowerCase(Locale.ROOT);
            if (SECRET_FIELDS.contains(normalizedField)) {
                return "[REDACTED]";
            }
            if (CERT_FIELDS.contains(normalizedField)) {
                if (value == null || value.isEmpty()) {
                    return "<empty>";
                }
                return "[CERT len=" + value.length() + "]";
            }
        }
        return sanitize(value);
    }

}