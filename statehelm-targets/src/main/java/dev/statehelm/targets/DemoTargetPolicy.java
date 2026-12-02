package dev.statehelm.targets;

import java.net.URI;
import java.util.Locale;
import java.util.Set;
import java.util.function.IntSupplier;
import java.util.stream.Collectors;

/**
 * Demo-mode allowlist for HTTP task targets, evaluated BEFORE any DNS lookup.
 *
 * <p>Two kinds of target can pass:
 * <ul>
 *   <li>the application's own built-in demo endpoints, matched by exact literal host
 *       ({@value #SELF_HOST}), exact port (the port the app is listening on) and the path prefix
 *       {@value #DEMO_PATH_PREFIX}, after URL normalization. No wildcard, no host aliases, no
 *       redirects. These are the ONLY requests allowed to reach a loopback address, and they use a
 *       dedicated connection path (see {@link HttpTaskInvoker}) that can resolve nothing else;</li>
 *   <li>hosts listed in {@code statehelm.demo.allowed-hosts} (exact host or {@code host:port},
 *       case-insensitive), which still go through the normal {@link SsrfGuard}.</li>
 * </ul>
 * Everything else is denied.
 */
public final class DemoTargetPolicy {

    /** The only loopback literal ever permitted. */
    public static final String SELF_HOST = "127.0.0.1";
    public static final String DEMO_PATH_PREFIX = "/demo/";
    public static final String DENIED_MESSAGE = "target not allowed in demo mode";

    /** Outcome of evaluating a target URI. */
    public enum Decision {
        /** Not allowlisted: fail the task before any DNS lookup. */
        DENY,
        /** The app's own demo endpoint: use the loopback-only connection path. */
        SELF_LOOPBACK,
        /** Allowlisted public host: continue through the normal SSRF guard. */
        ALLOWLISTED_HOST
    }

    private final IntSupplier selfPort;
    private final Set<String> allowedHosts;

    /**
     * @param selfPort supplies the port the app listens on (resolved lazily because it may be
     *     assigned after startup)
     * @param allowedHosts extra exact hosts or {@code host:port} entries
     */
    public DemoTargetPolicy(IntSupplier selfPort, Set<String> allowedHosts) {
        this.selfPort = selfPort;
        this.allowedHosts =
                allowedHosts == null
                        ? Set.of()
                        : allowedHosts.stream()
                                .filter(h -> h != null && !h.isBlank())
                                .map(h -> h.trim().toLowerCase(Locale.ROOT))
                                .collect(Collectors.toUnmodifiableSet());
    }

    /** Evaluates the (already parsed) target URI without touching the network. */
    public Decision evaluate(URI raw) {
        if (raw == null || raw.getRawUserInfo() != null || raw.getHost() == null || raw.isOpaque()) {
            return Decision.DENY;
        }
        URI uri = raw.normalize();
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (isSelfEndpoint(uri, scheme, host)) {
            return Decision.SELF_LOOPBACK;
        }
        if (isAllowlisted(uri, host)) {
            return Decision.ALLOWLISTED_HOST;
        }
        return Decision.DENY;
    }

    private boolean isSelfEndpoint(URI uri, String scheme, String host) {
        if (!"http".equals(scheme) || !SELF_HOST.equals(host)) {
            return false;
        }
        int port = selfPort.getAsInt();
        if (port <= 0 || uri.getPort() != port) {
            return false;
        }
        String rawPath = uri.getRawPath();
        return rawPath != null
                && rawPath.startsWith(DEMO_PATH_PREFIX)
                && rawPath.length() > DEMO_PATH_PREFIX.length()
                && isPlainPath(rawPath);
    }

    /** Rejects encoded, dotted, backslash or parameterised path tricks. */
    private static boolean isPlainPath(String rawPath) {
        if (rawPath.indexOf('%') >= 0 || rawPath.indexOf('\\') >= 0 || rawPath.indexOf(';') >= 0) {
            return false;
        }
        for (String segment : rawPath.split("/", -1)) {
            if (segment.equals(".") || segment.equals("..")) {
                return false;
            }
        }
        return true;
    }

    private boolean isAllowlisted(URI uri, String host) {
        if (allowedHosts.contains(host)) {
            return true;
        }
        return uri.getPort() > 0 && allowedHosts.contains(host + ":" + uri.getPort());
    }
}
