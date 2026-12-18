package com.warkop.launcher;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Process-local exact-value redaction for credentials and generated secrets. */
final class SensitiveLogRedactor {
    private static final Object LOCK = new Object();
    private static final List<char[]> SECRETS = new ArrayList<>();

    private SensitiveLogRedactor() { }

    static Registration register(char[]... values) {
        List<char[]> registered = new ArrayList<>();
        synchronized (LOCK) {
            if (values != null) {
                for (char[] value : values) {
                    if (value != null && value.length > 0) {
                        char[] copy = value.clone();
                        SECRETS.add(copy);
                        registered.add(copy);
                    }
                }
            }
        }
        return new Registration(registered);
    }

    static Registration register(String value) {
        if (value == null || value.isEmpty()) return new Registration(List.of());
        char[] temporary = value.toCharArray();
        try { return register(temporary); }
        finally { Arrays.fill(temporary, '\0'); }
    }

    static String redact(String value) {
        if (value == null || value.isEmpty()) return value;
        String sanitized;
        synchronized (LOCK) {
            sanitized = value;
            for (char[] secret : SECRETS) sanitized = replace(sanitized, secret);
        }
        sanitized = sanitized.replaceAll("(?i)(password|passwd|pwd|secret|token|credential)(\\s*[=:]\\s*)(\"[^\"]*\"|'[^']*'|[^\\s,;]+)", "$1$2[REDACTED]");
        return sanitized.replaceAll("(?i)(jdbc:[^\\s?]+\\?[^\\s]*?(?:password|passwd)=)([^&\\s]+)", "$1[REDACTED]");
    }

    private static String replace(String source, char[] secret) {
        if (secret.length == 0 || source.length() < secret.length) return source;
        StringBuilder result = null;
        int copiedThrough = 0;
        for (int at = 0; at <= source.length() - secret.length;) {
            int found = indexOf(source, secret, at);
            if (found < 0) break;
            if (result == null) result = new StringBuilder(source.length());
            result.append(source, copiedThrough, found).append("[REDACTED]");
            copiedThrough = found + secret.length;
            at = copiedThrough;
        }
        return result == null ? source : result.append(source, copiedThrough, source.length()).toString();
    }

    private static int indexOf(String source, char[] target, int from) {
        for (int i = from; i <= source.length() - target.length; i++) {
            int j = 0;
            while (j < target.length && source.charAt(i + j) == target[j]) j++;
            if (j == target.length) return i;
        }
        return -1;
    }

    static final class Registration implements AutoCloseable {
        private List<char[]> registered;
        private Registration(List<char[]> registered) { this.registered = registered; }
        @Override public void close() {
            synchronized (LOCK) {
                if (registered == null) return;
                for (char[] secret : registered) {
                    SECRETS.remove(secret);
                    Arrays.fill(secret, '\0');
                }
                registered = null;
            }
        }
    }
}
