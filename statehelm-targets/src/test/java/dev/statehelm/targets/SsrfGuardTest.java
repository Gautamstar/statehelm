package dev.statehelm.targets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SsrfGuardTest {

    private final SsrfGuard strictGuard = new SsrfGuard();

    @ParameterizedTest
    @ValueSource(
            strings = {
                "127.0.0.1",
                "127.255.255.254",
                "169.254.169.254",
                "169.254.0.1",
                "10.0.0.1",
                "10.255.255.254",
                "172.16.0.1",
                "172.31.255.254",
                "192.168.0.1",
                "192.168.1.10",
                "0.0.0.0",
                "100.64.0.1",
                "224.0.0.1",
                "255.255.255.255",
                "::1",
                "::",
                "fc00::1",
                "fd12:3456:789a::1",
                "fe80::1",
                "ff02::1",
                "::ffff:127.0.0.1",
                "::ffff:169.254.169.254",
                "::ffff:10.0.0.1",
                "::ffff:172.16.0.1",
                "::ffff:192.168.1.1"
            })
    void rejectsBlockedAddresses(String ipLiteral) throws Exception {
        InetAddress addr = InetAddress.getByName(ipLiteral);
        assertThatThrownBy(() -> strictGuard.validateAddress(addr))
                .isInstanceOf(SsrfBlockedException.class);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "93.184.216.34",
                "8.8.8.8",
                "172.15.255.255",
                "172.32.0.1",
                "192.167.1.1",
                "2606:2800:220:1:248:1893:25c8:1946"
            })
    void allowsPublicAddresses(String ipLiteral) throws Exception {
        InetAddress addr = InetAddress.getByName(ipLiteral);
        assertThatCode(() -> strictGuard.validateAddress(addr)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "198.18.0.1",
                "198.19.255.254",
                "192.0.0.8",
                "192.0.2.1",
                "198.51.100.7",
                "203.0.113.9",
                "2001:db8::1",
                "2002:7f00:1::1",
                "2002:a9fe:a9fe::1"
            })
    void rejectsReservedDocumentationAndSixToFourRanges(String literal) throws Exception {
        InetAddress address = InetAddress.getByName(literal);
        assertThatThrownBy(() -> strictGuard.validateAddress(address))
                .isInstanceOf(SsrfBlockedException.class);
    }

    @Test
    void allowsSixToFourEmbeddingPublicAddress() throws Exception {
        assertThatCode(() -> strictGuard.validateAddress(InetAddress.getByName("2002:0808:0808::1")))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsRaw16ByteIpv4MappedIpv6Addresses() {
        byte[] mappedLoopback =
                new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xFF, (byte) 0xFF, 127, 0, 0, 1};
        byte[] mappedMetadata =
                new byte[] {
                    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xFF, (byte) 0xFF, (byte) 169, (byte) 254,
                    (byte) 169, (byte) 254
                };
        byte[] mappedPrivate =
                new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xFF, (byte) 0xFF, 10, 0, 0, 5};
        byte[] mappedPublic =
                new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xFF, (byte) 0xFF, 93, (byte) 184,
                    (byte) 216, 34};

        assertThatThrownBy(() -> strictGuard.validateRawBytes(mappedLoopback, "::ffff:127.0.0.1"))
                .isInstanceOf(SsrfBlockedException.class);
        assertThatThrownBy(
                        () ->
                                strictGuard.validateRawBytes(
                                        mappedMetadata, "::ffff:169.254.169.254"))
                .isInstanceOf(SsrfBlockedException.class);
        assertThatThrownBy(() -> strictGuard.validateRawBytes(mappedPrivate, "::ffff:10.0.0.5"))
                .isInstanceOf(SsrfBlockedException.class);
        assertThatCode(() -> strictGuard.validateRawBytes(mappedPublic, "::ffff:93.184.216.34"))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsBracketedIpv6MetadataAndLoopbackUris() {
        assertThatThrownBy(
                        () -> strictGuard.resolveAndValidate(URI.create("http://[::1]:8080/task")))
                .isInstanceOf(SsrfBlockedException.class);
        assertThatThrownBy(
                        () ->
                                strictGuard.resolveAndValidate(
                                        URI.create("http://[::ffff:169.254.169.254]/latest")))
                .isInstanceOf(SsrfBlockedException.class);
    }

    @Test
    void catchesDnsRebindingOnSubsequentResolution() throws Exception {
        InetAddress publicIp = InetAddress.getByName("93.184.216.34");
        InetAddress metadataIp = InetAddress.getByName("169.254.169.254");
        AtomicInteger lookupCount = new AtomicInteger();

        SsrfGuard guard =
                new SsrfGuard(
                        false,
                        host -> {
                            int attempt = lookupCount.incrementAndGet();
                            return attempt == 1
                                    ? new InetAddress[] {publicIp}
                                    : new InetAddress[] {metadataIp};
                        });

        URI uri = URI.create("https://rebind.example.test/webhook");
        List<InetAddress> first = guard.resolveAndValidate(uri);
        assertThat(first).containsExactly(publicIp);

        assertThatThrownBy(() -> guard.resolveAndValidate(uri))
                .isInstanceOf(SsrfBlockedException.class)
                .hasMessageContaining("169.254.169.254");
        assertThat(lookupCount.get()).isEqualTo(2);
    }

    @Test
    void rejectsHostWhenAnyResolvedAddressIsBlocked() throws Exception {
        InetAddress publicIp = InetAddress.getByName("93.184.216.34");
        InetAddress privateIp = InetAddress.getByName("10.0.0.42");
        SsrfGuard guard =
                new SsrfGuard(false, host -> new InetAddress[] {publicIp, privateIp});

        assertThatThrownBy(
                        () ->
                                guard.resolveAndValidate(
                                        URI.create("https://dual-homed.example.test/hook")))
                .isInstanceOf(SsrfBlockedException.class);
    }

    @Test
    void explicitTestFlagAllowsPrivateAddresses() {
        SsrfGuard testGuard = new SsrfGuard(true);
        assertThat(testGuard.isAllowPrivateAddresses()).isTrue();
        assertThatCode(
                        () ->
                                testGuard.resolveAndValidate(
                                        URI.create("http://127.0.0.1:8080/callback")))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsUnresolvableOrMissingHost() {
        SsrfGuard failingDns =
                new SsrfGuard(
                        false,
                        host -> {
                            throw new UnknownHostException(host);
                        });
        assertThatThrownBy(
                        () ->
                                failingDns.resolveAndValidate(
                                        URI.create("https://nonexistent.invalid/task")))
                .isInstanceOf(SsrfBlockedException.class);
        assertThatThrownBy(() -> strictGuard.resolveAndValidate(null))
                .isInstanceOf(SsrfBlockedException.class);
        assertThatThrownBy(() -> strictGuard.resolveAndValidate(URI.create("/relative/path")))
                .isInstanceOf(SsrfBlockedException.class);
    }
}
