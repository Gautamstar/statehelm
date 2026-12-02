package dev.statehelm.api.demo;

import jakarta.servlet.http.HttpServletRequest;

/** Identifies the client a request is rate limited and capped as. */
public final class DemoClientResolver {

    public static final String CLIENT_ATTRIBUTE = DemoClientResolver.class.getName() + ".client";
    static final String CF_HEADER = "CF-Connecting-IP";
    private static final int MAX_KEY_LENGTH = 64;

    private final boolean trustCfHeader;

    public DemoClientResolver(boolean trustCfHeader) {
        this.trustCfHeader = trustCfHeader;
    }

    /**
     * Uses {@code CF-Connecting-IP} only when explicitly trusted (and well formed), otherwise the
     * socket's remote address, which a client cannot spoof.
     */
    public String resolve(HttpServletRequest request) {
        if (trustCfHeader) {
            String cf = request.getHeader(CF_HEADER);
            if (cf != null && !cf.isBlank() && cf.length() <= MAX_KEY_LENGTH && cf.matches("[0-9a-fA-F:.]+")) {
                return cf.trim();
            }
        }
        String remote = request.getRemoteAddr();
        return remote == null || remote.isBlank() ? "unknown" : remote;
    }
}
