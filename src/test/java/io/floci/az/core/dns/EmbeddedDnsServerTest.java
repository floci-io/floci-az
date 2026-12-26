package io.floci.az.core.dns;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.tls.TlsConfigSource;
import io.floci.core.dns.DnsForwarder;
import io.floci.core.dns.DnsPackets;
import io.floci.core.dns.DnsQuery;
import io.floci.core.dns.DnsResolver;
import io.floci.core.dns.EmulatorNamesResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EmbeddedDnsServerTest {

    private EmulatorNamesResolver dns;

    @BeforeEach
    void setUp() {
        dns = names(List.of("myapp.internal"), false);
    }

    // ── matchesSuffix — configured suffix ────────────────────────────────────

    @Test
    void matchesSuffix_exactMatch() {
        assertTrue(dns.matches("myapp.internal"));
    }

    @Test
    void matchesSuffix_singleSubdomain() {
        assertTrue(dns.matches("mystorageaccount.myapp.internal"));
    }

    @Test
    void matchesSuffix_deeplyNested() {
        assertTrue(dns.matches("deeply.nested.host.myapp.internal"));
    }

    @Test
    void matchesSuffix_caseInsensitive() {
        assertTrue(dns.matches("MyAccount.MyApp.INTERNAL"));
    }

    @Test
    void matchesSuffix_noMatch() {
        assertFalse(dns.matches("mystorageaccount.blob.core.windows.net"));
    }

    @Test
    void matchesSuffix_partialSuffixNoMatch() {
        assertFalse(dns.matches("internal"));
    }

    @Test
    void matchesSuffix_nullAndEmpty() {
        assertFalse(dns.matches(null));
        assertFalse(dns.matches(""));
    }

    // ── matchesSuffix — built-in emulator domain ──────────────────────────────

    @Test
    void matchesSuffix_localhostFlociIo_exact() {
        assertTrue(dns.matches("localhost.floci.io"));
    }

    @Test
    void matchesSuffix_localhostFlociIo_subdomain() {
        assertTrue(dns.matches("mystorageaccount.localhost.floci.io"));
    }

    // bare *.floci.io (without localhost.) must NOT match — only *.localhost.floci.io is registered
    @Test
    void matchesSuffix_bareFlociIoSubdomainNoMatch() {
        assertFalse(dns.matches("mystorageaccount.floci.io"));
    }

    // ── resolveARecord ────────────────────────────────────────────────────────

    @Test
    void resolveARecord_suffixMatchResolvesToOwnIp() {
        assertEquals("172.19.0.2",
                address(localAnswer(dns,
                        buildQuery("mystorageaccount.localhost.floci.io", (short) 1), "172.19.0.2").orElseThrow()));
    }

    @Test
    void aWildcardNameUnderTheDefaultDomainIsAnsweredWithTheEmulatorsAddress() {
        EmulatorNamesResolver noExtraSuffixes = names(List.of(), false);
        byte[] response = localAnswer(noExtraSuffixes, 
                buildQuery("mystorageaccount." + EmulatorNamesResolver.DEFAULT_SUFFIX, (short) 0x2468), "172.19.0.2")
            .orElseThrow(() -> new AssertionError("a name under the default domain must not be forwarded upstream"));

        ByteBuffer buf = ByteBuffer.wrap(response);
        assertEquals((short) 0x2468, buf.getShort(0));
        assertEquals(1, buf.getShort(6), "one answer record");
        byte[] address = new byte[4];
        buf.position(response.length - 4);
        buf.get(address);
        assertArrayEquals(new byte[] {(byte) 172, 19, 0, 2}, address);
    }

    @Test
    void resolveARecord_noMatchIsEmpty() {
        assertTrue(localAnswer(dns, buildQuery("example.com", (short) 1), "172.19.0.2").isEmpty());
    }

    // ── readName ──────────────────────────────────────────────────────────────

    @Test
    void readName_simple() {
        byte[] encoded = encodeName("mystorageaccount.localhost.floci.io");
        ByteBuffer buf = ByteBuffer.wrap(encoded);
        assertEquals("mystorageaccount.localhost.floci.io", DnsPackets.readName(buf, encoded));
    }

    @Test
    void readName_singleLabel() {
        byte[] encoded = encodeName("floci");
        ByteBuffer buf = ByteBuffer.wrap(encoded);
        assertEquals("floci", DnsPackets.readName(buf, encoded));
    }

    @Test
    void readName_withCompressionPointer() {
        // Build a buffer where the name at offset 4 is "floci.io" and
        // a pointer at offset 0 points to it.
        byte[] data = new byte[20];
        // pointer at offset 0 → offset 4
        data[0] = (byte) 0xC0;
        data[1] = 0x04;
        // "floci.io" at offset 4
        byte[] name = encodeName("floci.io");
        System.arraycopy(name, 0, data, 4, name.length);

        ByteBuffer buf = ByteBuffer.wrap(data);
        assertEquals("floci.io", DnsPackets.readName(buf, data));
    }

    // ── localAnswer ───────────────────────────────────────────────────────────

    private static final short TYPE_AAAA = 28;

    @Test
    void anIpv6QueryForAnOwnedNameIsAnsweredLocallyWithNoRecords() {
        EmulatorNamesResolver withPublicHosts = names(List.of(), true);
        byte[] query = buildQuery("management.azure.com", (short) 0x4321, TYPE_AAAA);

        byte[] response = localAnswer(withPublicHosts, query, "172.19.0.2").orElseThrow(
            () -> new AssertionError("an AAAA query for an owned name must not be forwarded upstream"));

        ByteBuffer buf = ByteBuffer.wrap(response);
        assertEquals((short) 0x4321, buf.getShort(0));
        short flags = buf.getShort(2);
        assertTrue((flags & 0x8000) != 0, "QR bit must be set");
        assertEquals(0, flags & 0x000F, "RCODE must be NOERROR, not NXDOMAIN, so the client falls back to IPv4");
        assertEquals(1, buf.getShort(4));
        assertEquals(0, buf.getShort(6));
        assertEquals(TYPE_AAAA, buf.getShort(query.length - 4), "the AAAA question is echoed");
        assertEquals(query.length, response.length, "the question is echoed and nothing follows it");
    }

    @Test
    void anIpv6QueryForAnyOtherNameIsForwarded() {
        EmulatorNamesResolver withPublicHosts = names(List.of(), true);

        assertTrue(localAnswer(withPublicHosts, buildQuery("example.com", (short) 7, TYPE_AAAA), "172.19.0.2").isEmpty());
    }

    @Test
    void anIpv4QueryForAnOwnedNameStillResolvesToTheEmulator() {
        EmulatorNamesResolver withPublicHosts = names(List.of(), true);
        byte[] response = localAnswer(withPublicHosts, buildQuery("management.azure.com", (short) 8), "172.19.0.2")
            .orElseThrow();

        ByteBuffer buf = ByteBuffer.wrap(response);
        assertEquals(1, buf.getShort(6));
        byte[] address = new byte[4];
        buf.position(response.length - 4);
        buf.get(address);
        assertArrayEquals(new byte[] {(byte) 172, 19, 0, 2}, address);
    }

    // ── buildAResponse ────────────────────────────────────────────────────────

    @Test
    void buildAResponse_hasCorrectTransactionId() {
        byte[] query = buildQuery("mystorageaccount.localhost.floci.io", (short) 0x1234);
        byte[] response = localAnswer(dns, query, "172.19.0.2").orElseThrow();
        short txId = ByteBuffer.wrap(response).getShort(0);
        assertEquals((short) 0x1234, txId);
    }

    @Test
    void buildAResponse_flagsIndicateResponse() {
        byte[] query = buildQuery("account.localhost.floci.io", (short) 1);
        byte[] response = localAnswer(dns, query, "10.0.0.1").orElseThrow();
        short flags = ByteBuffer.wrap(response).getShort(2);
        assertTrue((flags & 0x8000) != 0, "QR bit must be set");
    }

    @Test
    void buildAResponse_answerCountIsOne() {
        byte[] query = buildQuery("account.localhost.floci.io", (short) 2);
        byte[] response = localAnswer(dns, query, "10.0.0.1").orElseThrow();
        short ancount = ByteBuffer.wrap(response).getShort(6);
        assertEquals(1, ancount);
    }

    @Test
    void buildAResponse_ipAddressIsCorrect() {
        byte[] query = buildQuery("account.localhost.floci.io", (short) 3);
        byte[] response = localAnswer(dns, query, "172.19.0.42").orElseThrow();
        // IP starts at offset: 12 (header) + questionLength + 2+2+2+4+2 = questionLength + 24
        int questionLength = query.length - 12;
        ByteBuffer resp = ByteBuffer.wrap(response);
        resp.position(12 + questionLength + 10); // skip header + question + name-ptr(2) + type(2) + class(2) + ttl(4)
        short rdlen = resp.getShort();
        assertEquals(4, rdlen);
        assertEquals((byte) 172, resp.get());
        assertEquals((byte) 19, resp.get());
        assertEquals((byte) 0, resp.get());
        assertEquals((byte) 42, resp.get());
    }

    // ── composeUpstreams — forwarder upstream ordering ────────────────────────

    @Test
    void composeUpstreams_resolvConfFirstThenFallbacks() {
        List<String> upstreams = EmbeddedDnsServer.upstreams(
                List.of("192.168.65.7"), List.of("8.8.8.8", "8.8.4.4"), true);
        assertEquals(List.of("192.168.65.7", "8.8.8.8", "8.8.4.4"), upstreams);
    }

    @Test
    void composeUpstreams_usesDockerResolverBaselineWhenResolvConfEmpty() {
        List<String> upstreams = EmbeddedDnsServer.upstreams(
                List.of(), List.of("8.8.8.8"), true);
        // Docker's embedded resolver is the baseline, then the configured fallback.
        assertEquals(List.of("127.0.0.11", "8.8.8.8"), upstreams);
    }

    @Test
    void composeUpstreams_skipsLoopbackAndBlankEntries() {
        List<String> upstreams = EmbeddedDnsServer.upstreams(
                List.of("127.0.0.1", "  ", "10.0.0.2"), List.of("", "8.8.8.8"), true);
        assertEquals(List.of("10.0.0.2", "8.8.8.8"), upstreams);
    }

    @Test
    void composeUpstreams_dedupesAcrossResolvConfAndFallbacks() {
        List<String> upstreams = EmbeddedDnsServer.upstreams(
                List.of("8.8.8.8"), List.of("8.8.8.8", "8.8.4.4"), true);
        assertEquals(List.of("8.8.8.8", "8.8.4.4"), upstreams);
    }

    @Test
    void composeUpstreams_toleratesNullFallbacks() {
        List<String> upstreams = EmbeddedDnsServer.upstreams(List.of("10.0.0.2"), null, true);
        assertEquals(List.of("10.0.0.2"), upstreams);
    }

    @Test
    void composeUpstreams_omitsPublicFallbacksWhenDisabled() {
        // FLOCI_AZ_DNS_CONTAINER_FALLBACK_ENABLED=false: no query may leave for a public
        // resolver in offline / locked-down networks.
        List<String> upstreams = EmbeddedDnsServer.upstreams(
                List.of("192.168.65.7"), List.of("8.8.8.8", "8.8.4.4"), false);
        assertEquals(List.of("192.168.65.7"), upstreams);
    }

    @Test
    void composeUpstreams_disabledFallbacksStillKeepDockerResolverBaseline() {
        List<String> upstreams = EmbeddedDnsServer.upstreams(
                List.of(), List.of("8.8.8.8"), false);
        assertEquals(List.of("127.0.0.11"), upstreams);
    }

    // ── forwarding — response buffer size regression guard ────────────────────

    @Test
    void forwardToUpstreams_returnsResponseLargerThan512BytesIntact() throws Exception {
        // Regression guard: a 512-byte receive buffer silently truncated EDNS0 responses from
        // CDN-backed public hosts, corrupting the answer forwarded back to function containers.
        byte[] query = buildQuery("business-api.tiktok.com", (short) 0x1234);
        byte[] bigResponse = Arrays.copyOf(query, 1500);
        bigResponse[2] |= (byte) 0x80; // QR
        for (int i = query.length; i < bigResponse.length; i++) {
            bigResponse[i] = (byte) (i & 0xFF);
        }

        try (DatagramSocket responder = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"))) {
            startResponder(responder, bigResponse);

            byte[] response = DnsForwarder.forwardToUpstreams(
                    query, List.of("127.0.0.1"), responder.getLocalPort());

            assertEquals(bigResponse.length, response.length,
                    "response larger than 512 bytes must be forwarded without truncation");
            assertArrayEquals(bigResponse, response);
        }
    }

    /** Replies to the first datagram received with a fixed payload, on a daemon thread. */
    private void startResponder(DatagramSocket responder, byte[] responsePayload) {
        Thread t = new Thread(() -> {
            try {
                DatagramPacket req = new DatagramPacket(new byte[4096], 4096);
                responder.receive(req);
                responder.send(new DatagramPacket(
                        responsePayload, responsePayload.length, req.getAddress(), req.getPort()));
            } catch (Exception ignored) {
                // socket closed when the test completes
            }
        });
        t.setDaemon(true);
        t.start();
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private static EmulatorNamesResolver names(List<String> extraSuffixes, boolean publicHosts) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.hostname()).thenReturn(Optional.empty());
        when(config.dns().extraSuffixes()).thenReturn(Optional.of(extraSuffixes));
        return EmbeddedDnsServer.ownNames(config, publicHosts);
    }

    /** The reply floci-az gives itself, or empty when the query is left to the upstream resolvers. */
    private static Optional<byte[]> localAnswer(EmulatorNamesResolver names, byte[] packet, String myIp) {
        DnsQuery query = DnsQuery.parse(packet).orElseThrow();
        return names.resolve(query, new DnsResolver.Client("172.19.0.9", myIp)) instanceof DnsResolver.Answer answer
                ? Optional.of(answer.response().encode(query)) : Optional.empty();
    }

    private static String address(byte[] response) {
        int end = response.length;
        return (response[end - 4] & 0xFF) + "." + (response[end - 3] & 0xFF) + "." + (response[end - 2] & 0xFF)
                + "." + (response[end - 1] & 0xFF);
    }

    private byte[] encodeName(String name) {
        String[] labels = name.split("\\.");
        int len = 1; // trailing zero
        for (String l : labels) {
            len += 1 + l.length();
        }
        byte[] buf = new byte[len];
        int pos = 0;
        for (String label : labels) {
            buf[pos++] = (byte) label.length();
            for (char c : label.toCharArray()) {
                buf[pos++] = (byte) c;
            }
        }
        buf[pos] = 0;
        return buf;
    }

    private byte[] buildQuery(String name, short txId) {
        return buildQuery(name, txId, (short) 1);
    }

    private byte[] buildQuery(String name, short txId, short type) {
        byte[] encodedName = encodeName(name);
        // header(12) + name + type(2) + class(2)
        ByteBuffer buf = ByteBuffer.allocate(12 + encodedName.length + 4);
        buf.putShort(txId);
        buf.putShort((short) 0x0100); // standard query, RD=1
        buf.putShort((short) 1);       // qdcount
        buf.putShort((short) 0);
        buf.putShort((short) 0);
        buf.putShort((short) 0);
        buf.put(encodedName);
        buf.putShort(type);
        buf.putShort((short) 1); // class IN
        return buf.array();
    }

    @Test
    void azuresPublicHostsAreAnsweredOnlyWhenAddedToTheSuffixes() {
        assertFalse(dns.matches("management.azure.com"));

        EmulatorNamesResolver withPublicHosts = names(List.of(), true);

        TlsConfigSource.PUBLIC_HOSTS.forEach(host -> assertTrue(withPublicHosts.matches(host), host));
        assertFalse(withPublicHosts.matches("azure.com"));
    }
}
