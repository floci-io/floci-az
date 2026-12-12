package io.floci.az.core.auth;

import io.floci.az.core.SignedIdentifiers;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StorageSasTokenTest {

    @Test
    void parsesUserDelegationFields() {
        StorageSasToken token = StorageSasToken.from(Map.ofEntries(
                Map.entry("sv", "2024-11-04"),
                Map.entry("sig", "abc+/="),
                Map.entry("sp", "racwdl"),
                Map.entry("sr", "b"),
                Map.entry("st", "2026-07-15T10:00:00Z"),
                Map.entry("se", "2026-07-15T11:00:00Z"),
                Map.entry("skoid", UserDelegationKeyMaterial.SIGNED_OBJECT_ID),
                Map.entry("sktid", UserDelegationKeyMaterial.SIGNED_TENANT_ID),
                Map.entry("skt", "2026-07-15T10:00:00Z"),
                Map.entry("ske", "2026-07-15T11:00:00Z"),
                Map.entry("sks", "b"),
                Map.entry("skv", "2024-11-04"),
                Map.entry("sdd", "2"),
                Map.entry("ses", "scope"),
                Map.entry("snapshot", "2026-07-15T10:30:00Z"),
                Map.entry("skdutid", "delegated-tenant"),
                Map.entry("sduoid", "delegated-user"),
                Map.entry("srh", "x-ms-client-request-id"),
                Map.entry("srq", "operation")
        )).orElseThrow();

        assertThat(token.version(), equalTo("2024-11-04"));
        assertThat(token.signature(), equalTo("abc+/="));
        assertThat(token.permissions(), equalTo("racwdl"));
        assertThat(token.resource(), equalTo("b"));
        assertThat(token.signedObjectId(), equalTo(UserDelegationKeyMaterial.SIGNED_OBJECT_ID));
        assertThat(token.directoryDepth(), equalTo("2"));
        assertThat(token.encryptionScope(), equalTo("scope"));
        assertThat(token.snapshotTime(), equalTo("2026-07-15T10:30:00Z"));
        assertThat(token.delegatedUserTenantId(), equalTo("delegated-tenant"));
        assertThat(token.delegatedUserObjectId(), equalTo("delegated-user"));
        assertThat(token.signedRequestHeaders(), equalTo("x-ms-client-request-id"));
        assertThat(token.signedRequestQueryParameters(), equalTo("operation"));
        assertTrue(token.parsedStartTime().isPresent());
        assertTrue(token.parsedExpiryTime().isPresent());
        assertTrue(token.parsedSignedKeyStart().isPresent());
        assertTrue(token.parsedSignedKeyExpiry().isPresent());
    }

    @Test
    void ignoresQueriesWithoutSasMarkerFields() {
        assertTrue(StorageSasToken.from(Map.of("sv", "2024-11-04")).isEmpty());
        assertTrue(StorageSasToken.from(Map.of("sig", "abc")).isEmpty());
    }

    @Test
    void exposesMalformedDatesAsEmptyParsedValues() {
        StorageSasToken token = StorageSasToken.from(Map.of(
                "sv", "2024-11-04",
                "sig", "abc",
                "st", "not-a-date",
                "se", "also-not-a-date"
        )).orElseThrow();

        assertTrue(token.parsedStartTime().isEmpty());
        assertTrue(token.parsedExpiryTime().isEmpty());
    }

    private static final Instant NOW = Instant.parse("2026-07-15T10:30:00Z");
    private static final String NL = "\n";

    @Test
    void withStoredPolicyIsEmptyWhenThePolicyIsMissing() {
        assertTrue(token(Map.of()).withStoredPolicy(Optional.empty()).isEmpty());
    }

    @Test
    void withStoredPolicyKeepsTheTokenWhenThePolicyHasNoAccessPolicy() {
        StorageSasToken token = token(Map.of("sp", "r"));
        assertThat(token.withStoredPolicy(Optional.of(new SignedIdentifiers.SignedIdentifier("p1", null))),
                equalTo(Optional.of(token)));
    }

    @Test
    void withStoredPolicyTakesTheFieldsTheTokenLeavesOut() {
        StorageSasToken effective = token(Map.of()).withStoredPolicy(policy(" 2026-07-15T10:00:00Z ",
                "2026-07-15T11:00:00Z", "rw")).orElseThrow();

        assertThat(effective.startTime(), equalTo("2026-07-15T10:00:00Z"));
        assertThat(effective.expiryTime(), equalTo("2026-07-15T11:00:00Z"));
        assertThat(effective.permissions(), equalTo("rw"));
        assertThat(effective.signature(), equalTo("abc"));
    }

    @Test
    void withStoredPolicyKeepsTheTokensOwnFieldsWhenThePolicyLeavesThemBlank() {
        StorageSasToken effective = token(Map.of("st", "2026-07-15T09:00:00Z", "se", "2026-07-15T12:00:00Z",
                "sp", "d")).withStoredPolicy(policy(" ", null, "")).orElseThrow();

        assertThat(effective.startTime(), equalTo("2026-07-15T09:00:00Z"));
        assertThat(effective.expiryTime(), equalTo("2026-07-15T12:00:00Z"));
        assertThat(effective.permissions(), equalTo("d"));
    }

    @Test
    void withStoredPolicyRefusesAFieldSetInBoth() {
        Optional<SignedIdentifiers.SignedIdentifier> all = policy("2026-07-15T10:00:00Z", "2026-07-15T11:00:00Z", "r");

        assertTrue(token(Map.of("st", "2026-07-15T10:00:00Z")).withStoredPolicy(all).isEmpty());
        assertTrue(token(Map.of("se", "2026-07-15T11:00:00Z")).withStoredPolicy(all).isEmpty());
        assertTrue(token(Map.of("sp", "r")).withStoredPolicy(all).isEmpty());
        assertTrue(token(Map.of()).withStoredPolicy(all).isPresent());
    }

    @Test
    void isValidAtWithoutTimesIsAlwaysValid() {
        assertTrue(token(Map.of()).isValidAt(NOW));
    }

    @Test
    void isValidAtChecksTheStartInclusively() {
        assertTrue(token(Map.of("st", "2026-07-15T10:30:00Z")).isValidAt(NOW));
        assertTrue(token(Map.of("st", "2026-07-15T10:29:59Z")).isValidAt(NOW));
        assertFalse(token(Map.of("st", "2026-07-15T10:30:01Z")).isValidAt(NOW));
    }

    @Test
    void isValidAtChecksTheExpiryExclusively() {
        assertTrue(token(Map.of("se", "2026-07-15T10:30:01Z")).isValidAt(NOW));
        assertFalse(token(Map.of("se", "2026-07-15T10:30:00Z")).isValidAt(NOW));
        assertFalse(token(Map.of("se", "2026-07-15T10:29:59Z")).isValidAt(NOW));
    }

    @Test
    void isValidAtFailsATimeThatDoesNotParse() {
        assertFalse(token(Map.of("st", "soon")).isValidAt(NOW));
        assertFalse(token(Map.of("se", "later")).isValidAt(NOW));
    }

    @Test
    void grantsAllNeedsEveryLetter() {
        StorageSasToken token = token(Map.of("sp", "rwd"));

        assertTrue(token.grantsAll(""));
        assertTrue(token.grantsAll("rd"));
        assertFalse(token.grantsAll("rl"));
        assertFalse(token(Map.of()).grantsAll("r"));
    }

    @Test
    void grantsAnyOfNeedsOneWholeAlternative() {
        StorageSasToken token = token(Map.of("sp", "wd"));

        assertTrue(token.grantsAnyOf());
        assertTrue(token.grantsAnyOf("cd", "wd"));
        assertFalse(token.grantsAnyOf("cd", "rw"));
        assertFalse(token(Map.of("sp", "c")).grantsAnyOf("cd", "wd"));
    }

    @Test
    void accountStringToSignAddsTheEncryptionScopeFrom20201206() {
        Map<String, String> fields = Map.of("sp", "rl", "ss", "b", "srt", "sco", "st", "2026-07-15T10:00:00Z",
                "se", "2026-07-15T11:00:00Z", "sip", "127.0.0.1", "spr", "https", "ses", "scope");

        assertEquals(String.join(NL, "acct", "rl", "b", "sco", "2026-07-15T10:00:00Z", "2026-07-15T11:00:00Z",
                "127.0.0.1", "https", "2020-08-04", ""), token("2020-08-04", fields).accountStringToSign("acct"));
        assertEquals(String.join(NL, "acct", "rl", "b", "sco", "2026-07-15T10:00:00Z", "2026-07-15T11:00:00Z",
                "127.0.0.1", "https", "2020-12-06", "scope", ""),
                token("2020-12-06", fields).accountStringToSign("acct"));
        assertEquals(String.join(NL, "acct", "", "b", "sco", "", "", "", "", "2021-06-08", "", ""),
                token("2021-06-08", Map.of("ss", "b", "srt", "sco")).accountStringToSign("acct"));
    }

    @Test
    void anAccountSasNamesItsServicesAndResourceTypes() {
        assertTrue(token(Map.of("ss", "b", "srt", "o")).isAccountSas());
        assertFalse(token(Map.of("ss", "b")).isAccountSas());
        assertFalse(token(Map.of("srt", "o")).isAccountSas());
    }

    private static StorageSasToken token(Map<String, String> fields) {
        return token("2020-12-06", fields);
    }

    private static StorageSasToken token(String version, Map<String, String> fields) {
        Map<String, String> query = new HashMap<>(fields);
        query.put("sv", version);
        query.put("sig", "abc");
        return StorageSasToken.from(query).orElseThrow();
    }

    @Test
    void signedProtocolAdmitsOnlyTheSchemesLearnPermits() {
        assertTrue(withProtocol(null).allowsScheme("http"));
        assertTrue(withProtocol("https,http").allowsScheme("http"));
        assertTrue(withProtocol("https,http").allowsScheme("https"));
        assertTrue(withProtocol("https").allowsScheme("https"));
        assertFalse(withProtocol("https").allowsScheme("http"));
    }

    @Test
    void signedProtocolHttpsIsReadInAnyCase() {
        assertTrue(withProtocol("HTTPS").allowsScheme("https"));
        assertFalse(withProtocol("HTTPS").allowsScheme("http"));
    }

    @Test
    void aSignedProtocolLearnDoesNotPermitAdmitsNeitherScheme() {
        assertFalse(withProtocol("http").allowsScheme("http"));
        assertFalse(withProtocol("http").allowsScheme("https"));
        assertFalse(withProtocol("ftp").allowsScheme("https"));
    }

    private static StorageSasToken withProtocol(String protocol) {
        Map<String, String> query = new HashMap<>(Map.of("sv", "2020-12-06", "sig", "abc", "sp", "r"));
        if (protocol != null) {
            query.put("spr", protocol);
        }
        return StorageSasToken.from(query).orElseThrow();
    }

    private static Optional<SignedIdentifiers.SignedIdentifier> policy(String start, String expiry, String permission) {
        return Optional.of(new SignedIdentifiers.SignedIdentifier("p1",
                new SignedIdentifiers.AccessPolicy(start, expiry, permission)));
    }
}
