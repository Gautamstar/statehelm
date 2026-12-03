package dev.statehelm.targets;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Objects;

/**
 * Guards outbound target invocations against Server-Side Request Forgery (SSRF).
 *
 * <p>Resolves target hostnames fresh on every check (no caching) so DNS rebinding is caught at
 * connect time, and rejects loopback, link-local (including cloud metadata 169.254.169.254),
 * RFC 1918 private ranges, carrier-grade NAT, IPv6 unique-local, IPv6 loopback, multicast,
 * unspecified, and IPv4-mapped IPv6 forms targeting blocked addresses.
 */
public final class SsrfGuard {

    /** DNS lookup strategy, injectable for deterministic testing of DNS rebinding. */
    @FunctionalInterface
    public interface DnsResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private final boolean allowPrivateAddresses;
    private final DnsResolver dnsResolver;

    /** Creates a strict guard that blocks all private, loopback, and link-local addresses. */
    public SsrfGuard() {
        this(false, InetAddress::getAllByName);
    }

    /**
     * Creates a guard with an explicit test flag to permit private/loopback addresses.
     *
     * @param allowPrivateAddresses must be {@code false} in production; set {@code true} only in
     *     tests targeting localhost
     */
    public SsrfGuard(boolean allowPrivateAddresses) {
        this(allowPrivateAddresses, InetAddress::getAllByName);
    }

    /** Creates a guard with an explicit private-address flag and custom DNS resolver. */
    public SsrfGuard(boolean allowPrivateAddresses, DnsResolver dnsResolver) {
        this.allowPrivateAddresses = allowPrivateAddresses;
        this.dnsResolver = Objects.requireNonNull(dnsResolver, "dnsResolver must not be null");
    }

    /** Whether loopback, private and link-local targets are permitted (development only). */
    public boolean isAllowPrivateAddresses() {
        return allowPrivateAddresses;
    }

    /**
     * Resolves and validates the host of the given URI. Always performs a fresh DNS lookup so
     * connect-time re-checks catch DNS rebinding.
     */
    public List<InetAddress> resolveAndValidate(URI uri) {
        if (uri == null) {
            throw new SsrfBlockedException("Target URI must not be null");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new SsrfBlockedException("Target URI has no host: " + uri);
        }
        return resolveAndValidateHost(stripIpv6Brackets(host));
    }

    /**
     * Resolves the given hostname fresh via DNS and validates every returned address.
     */
    public List<InetAddress> resolveAndValidateHost(String host) {
        if (host == null || host.isBlank()) {
            throw new SsrfBlockedException("Target host must not be blank");
        }
        String normalizedHost = stripIpv6Brackets(host.trim());
        InetAddress[] addresses;
        try {
            addresses = dnsResolver.resolve(normalizedHost);
        } catch (UnknownHostException e) {
            throw new SsrfBlockedException("Unable to resolve host: " + normalizedHost, e);
        }
        if (addresses == null || addresses.length == 0) {
            throw new SsrfBlockedException("Host resolved to no addresses: " + normalizedHost);
        }
        if (!allowPrivateAddresses) {
            for (InetAddress address : addresses) {
                validateAddress(address);
            }
        }
        return List.of(addresses);
    }

    /** Validates a single resolved {@link InetAddress} against the blocked ranges. */
    public void validateAddress(InetAddress address) {
        if (allowPrivateAddresses) {
            return;
        }
        if (address == null) {
            throw new SsrfBlockedException("Resolved address is null");
        }
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            throw new SsrfBlockedException("Blocked target address: " + address.getHostAddress());
        }
        validateRawBytes(address.getAddress(), address.getHostAddress());
    }

    /**
     * Validates raw IPv4 (4-byte) or IPv6 (16-byte) address bytes, including IPv4-mapped IPv6
     * addresses ({@code ::ffff:0:0/96}).
     */
    public void validateRawBytes(byte[] bytes, String display) {
        if (allowPrivateAddresses) {
            return;
        }
        if (bytes == null || (bytes.length != 4 && bytes.length != 16)) {
            throw new SsrfBlockedException("Invalid IP address byte length for: " + display);
        }
        if (bytes.length == 4) {
            if (isBlockedIpv4(bytes, 0)) {
                throw new SsrfBlockedException("Blocked IPv4 target address: " + display);
            }
            return;
        }
        if (isBlockedIpv6(bytes)) {
            throw new SsrfBlockedException("Blocked IPv6 target address: " + display);
        }
    }

    private static boolean isBlockedIpv4(byte[] bytes, int offset) {
        int a = bytes[offset] & 0xFF;
        int b = bytes[offset + 1] & 0xFF;
        int c = bytes[offset + 2] & 0xFF;
        // 198.18.0.0/15 (benchmarking)
        if (a == 198 && (b & 0xFE) == 18) {
            return true;
        }
        // 192.0.0.0/24 (IETF protocol assignments) and 192.0.2.0/24 (TEST-NET-1)
        if (a == 192 && b == 0 && (c == 0 || c == 2)) {
            return true;
        }
        // 198.51.100.0/24 (TEST-NET-2) and 203.0.113.0/24 (TEST-NET-3)
        if ((a == 198 && b == 51 && c == 100) || (a == 203 && b == 0 && c == 113)) {
            return true;
        }
        // 0.0.0.0/8 (unspecified / this network)
        if (a == 0) {
            return true;
        }
        // 10.0.0.0/8 (RFC 1918 private)
        if (a == 10) {
            return true;
        }
        // 100.64.0.0/10 (RFC 6598 carrier-grade NAT)
        if (a == 100 && (b & 0xC0) == 64) {
            return true;
        }
        // 127.0.0.0/8 (loopback)
        if (a == 127) {
            return true;
        }
        // 169.254.0.0/16 (link-local, includes cloud metadata 169.254.169.254)
        if (a == 169 && b == 254) {
            return true;
        }
        // 172.16.0.0/12 (RFC 1918 private)
        if (a == 172 && (b & 0xF0) == 16) {
            return true;
        }
        // 192.168.0.0/16 (RFC 1918 private)
        if (a == 192 && b == 168) {
            return true;
        }
        // 224.0.0.0/4 (multicast) and 240.0.0.0/4 (reserved / broadcast)
        return a >= 224;
    }

    private static boolean isBlockedIpv6(byte[] b) {
        // Unspecified (::) and loopback (::1)
        if (allZero(b, 0, 15) && (b[15] == 0 || b[15] == 1)) {
            return true;
        }
        // IPv4-mapped IPv6 (::ffff:0:0/96)
        if (allZero(b, 0, 10) && (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF) {
            return isBlockedIpv4(b, 12);
        }
        // Deprecated IPv4-compatible IPv6 (::/96)
        if (allZero(b, 0, 12)) {
            return isBlockedIpv4(b, 12);
        }
        // NAT64 well-known prefix (64:ff9b::/96)
        if (b[0] == 0x00 && b[1] == 0x64 && (b[2] & 0xFF) == 0xFF && (b[3] & 0xFF) == 0x9B
                && allZero(b, 4, 12)) {
            return isBlockedIpv4(b, 12);
        }
        int first = b[0] & 0xFF;
        int second = b[1] & 0xFF;
        // Documentation range (2001:db8::/32)
        if (first == 0x20 && second == 0x01 && b[2] == 0x0D && (b[3] & 0xFF) == 0xB8) {
            return true;
        }
        // 6to4 (2002::/16) embedding an IPv4 address in bytes 2..5
        if (first == 0x20 && second == 0x02 && isBlockedIpv4(b, 2)) {
            return true;
        }
        // Unique-local (fc00::/7)
        if ((first & 0xFE) == 0xFC) {
            return true;
        }
        // Link-local (fe80::/10)
        if (first == 0xFE && (second & 0xC0) == 0x80) {
            return true;
        }
        // Deprecated site-local (fec0::/10)
        if (first == 0xFE && (second & 0xC0) == 0xC0) {
            return true;
        }
        // Multicast (ff00::/8)
        return first == 0xFF;
    }

    private static boolean allZero(byte[] bytes, int fromInclusive, int toExclusive) {
        for (int i = fromInclusive; i < toExclusive; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return true;
    }

    private static String stripIpv6Brackets(String host) {
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }
}
