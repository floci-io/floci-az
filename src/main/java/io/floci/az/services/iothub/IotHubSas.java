package io.floci.az.services.iothub;

import io.floci.az.core.AzureRequest;
import io.floci.az.services.iothub.IotHubModels.AccessPolicy;
import io.floci.az.services.iothub.IotHubModels.Device;
import io.floci.az.services.iothub.IotHubModels.IotHubResource;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Checks the shared access signature a service client signs a registry request with, as IoT Hub documents it:
 * {@code SharedAccessSignature sr={resource URI}&sig={signature}&se={expiry}&skn={policy}}, where the signature is
 * HMAC-SHA256 of the URL-encoded, lower-case resource URI, a newline and the expiry, keyed with a policy key decoded
 * from base64.
 *
 * <p>A device signs the token it connects with the same way, with one of its own symmetric keys, for
 * {@code sr={host}/devices/{deviceId}} and without {@code skn}: see {@link #checkDevice}.
 *
 * <p>Every registry request is checked, whatever the parity overrides: the hub's keys are what tell its callers
 * apart. Nothing here logs the token, its signature or a key.
 */
public final class IotHubSas {

    private static final String SCHEME = "SharedAccessSignature ";
    private static final String HMAC = "HmacSHA256";

    /** What a registry operation needs from the policy that signed it. */
    enum Access {
        /** Reading identities: {@code RegistryRead}, or {@code RegistryWrite}, which includes it. */
        READ,
        /** Creating, changing and deleting identities: {@code RegistryWrite}. */
        WRITE
    }

    /** Which of a device's two keys signed its token. */
    public enum DeviceKey {
        PRIMARY,
        SECONDARY
    }

    /**
     * What checking a device's token found: why the device may not connect, or, when it may, until when and with
     * which key. A session signed with a key stays valid while that key does, and ends at the expiry.
     *
     * @param refusal   why the token is refused, or empty when it is good
     * @param expiresAt the token's {@code se}, in seconds since the epoch; 0 when refused
     * @param key       the key that signed the token; null when refused
     */
    public record DeviceCheck(Optional<String> refusal, long expiresAt, DeviceKey key) {

        static DeviceCheck refused(String reason) {
            return new DeviceCheck(Optional.of(reason), 0, null);
        }

        public boolean accepted() {
            return refusal.isEmpty();
        }
    }

    private IotHubSas() {
    }

    /**
     * Checks the token a device connects with, as the MQTT password carries it: a shared access signature for
     * {@code {hostName}/devices/{deviceId}}, signed with the device's primary or secondary key, unexpired, and with
     * no {@code skn}. The device ID in the resource matches case-sensitively, as device IDs do; the host name
     * ignores case. The device must be enabled and authenticate with symmetric keys.
     *
     * <p>A token signed with a policy's key ({@code skn} set, a policy with {@code DeviceConnect}) is refused:
     * floci-az accepts device keys only.
     *
     * @param token    the token, {@code SharedAccessSignature sr=...&sig=...&se=...}
     * @param hostName the hub's host name, such as {@code my-hub.azure-devices.net}
     * @param device   the device the connection names, as the registry holds it now
     */
    public static DeviceCheck checkDevice(String token, String hostName, Device device, Instant now) {
        if (token == null || !token.regionMatches(true, 0, SCHEME, 0, SCHEME.length())) {
            return DeviceCheck.refused("The password is not a shared access signature.");
        }
        Optional<Token> parsed = Token.parse(token.substring(SCHEME.length()));
        if (parsed.isEmpty()) {
            return DeviceCheck.refused(MALFORMED);
        }
        Token sas = parsed.get();
        if (sas.keyName() != null) {
            return DeviceCheck.refused("A token signed with a shared access policy cannot connect a device:"
                    + " sign it with the device's own key.");
        }
        if (!namesDevice(sas.resource(), hostName, device.deviceId())) {
            return DeviceCheck.refused(OTHER_RESOURCE);
        }
        Optional<String> unusable = sas.expiryProblem(now);
        if (unusable.isPresent()) {
            return DeviceCheck.refused(unusable.get());
        }
        if (!"sas".equals(device.authType())) {
            return DeviceCheck.refused("The device does not authenticate with symmetric keys.");
        }
        Optional<DeviceKey> key = signedBy(device.primaryKey(), device.secondaryKey(), sas.signedResource(),
                sas.expiry(), sas.signature()).map(primary -> primary ? DeviceKey.PRIMARY : DeviceKey.SECONDARY);
        if (key.isEmpty()) {
            return DeviceCheck.refused("The shared access signature is not valid for this device.");
        }
        if (!device.enabled()) {
            return DeviceCheck.refused("The device is disabled.");
        }
        return new DeviceCheck(Optional.empty(), sas.expiresAt(), key.get());
    }

    /** Whether {@code resource} is exactly {@code {hostName}/devices/{deviceId}}, the host ignoring case. */
    private static boolean namesDevice(String resource, String hostName, String deviceId) {
        String rest = resource;
        int scheme = rest.indexOf("://");
        if (scheme >= 0) {
            rest = rest.substring(scheme + 3);
        }
        int slash = rest.indexOf('/');
        if (slash < 0) {
            return false;
        }
        String host = withoutPort(rest.substring(0, slash).toLowerCase(Locale.ROOT));
        return host.equals(hostName.toLowerCase(Locale.ROOT)) && rest.substring(slash).equals("/devices/" + deviceId);
    }

    /**
     * Why the request may not perform {@code access} on {@code hub}, or empty when its token is good: signed with a
     * key of a policy of the hub that has the rights, for this hub, and not expired.
     *
     * @param hostName the hub's host name, which {@code sr} names; the host the request was sent to passes too, so a
     *                 client that addresses the hub by another name floci-az serves can sign for that name
     */
    static Optional<String> refusal(AzureRequest req, IotHubResource hub, String hostName, Access access,
                                    Instant now) {
        String header = req.headers() == null ? null : req.headers().getHeaderString("Authorization");
        if (header == null || !header.regionMatches(true, 0, SCHEME, 0, SCHEME.length())) {
            return Optional.of("The request carries no shared access signature.");
        }
        Optional<Token> parsed = Token.parse(header.substring(SCHEME.length()));
        if (parsed.isEmpty()) {
            return Optional.of(MALFORMED);
        }
        Token sas = parsed.get();
        String keyName = sas.keyName();
        if (keyName == null) {
            return Optional.of("A device's token cannot manage the identity registry.");
        }
        if (!addressesHub(sas.resource(), hostName, requestHost(req))) {
            return Optional.of(OTHER_RESOURCE);
        }
        Optional<String> unusable = sas.expiryProblem(now);
        if (unusable.isPresent()) {
            return unusable;
        }
        Optional<AccessPolicy> policy = hub.policies().stream()
                // Policy names match ignoring case, as the ARM side matches them.
                .filter(candidate -> candidate.keyName().equalsIgnoreCase(keyName))
                .findFirst();
        if (policy.isEmpty() || signedBy(policy.get().primaryKey(), policy.get().secondaryKey(),
                sas.signedResource(), sas.expiry(), sas.signature()).isEmpty()) {
            return Optional.of("The shared access signature is not valid for this hub.");
        }
        if (!permits(policy.get().rights(), access)) {
            return Optional.of("The policy '" + keyName + "' does not allow this operation.");
        }
        return Optional.empty();
    }

    /** Whether {@code rights}, in the spec's {@code AccessRights} spelling, allow {@code access}. */
    static boolean permits(String rights, Access access) {
        Set<String> granted = Arrays.stream(rights == null ? new String[0] : rights.split(","))
                .map(String::trim)
                .collect(Collectors.toSet());
        boolean write = granted.contains("RegistryWrite");
        return access == Access.WRITE ? write : write || granted.contains("RegistryRead");
    }

    private static final String MALFORMED = "The shared access signature is malformed.";
    private static final String OTHER_RESOURCE = "The shared access signature is for another resource.";

    /**
     * A token's fields, after its scheme. {@code sr} is kept as sent as well, since it is signed in that form.
     *
     * @param signedResource {@code sr} as sent
     * @param resource       {@code sr} decoded
     * @param signature      {@code sig} decoded
     * @param expiry         {@code se} decoded, not yet checked to be a number
     * @param keyName        {@code skn} decoded; null when the token has none
     */
    private record Token(String signedResource, String resource, String signature, String expiry, String keyName) {

        /**
         * The token's fields; empty when one is not well percent-encoded, or {@code sr}, {@code sig} or {@code se}
         * is missing.
         */
        static Optional<Token> parse(String afterScheme) {
            Map<String, String> raw = fields(afterScheme);
            Map<String, String> decoded = new HashMap<>();
            for (Map.Entry<String, String> field : raw.entrySet()) {
                Optional<String> value = decode(field.getValue());
                if (value.isEmpty()) {
                    return Optional.empty();
                }
                decoded.put(field.getKey(), value.get());
            }
            if (decoded.get("sr") == null || decoded.get("sig") == null || decoded.get("se") == null) {
                return Optional.empty();
            }
            return Optional.of(new Token(raw.get("sr"), decoded.get("sr"), decoded.get("sig"), decoded.get("se"),
                    decoded.get("skn")));
        }

        /** Why the token cannot be used at {@code now}: its expiry is not a number, or has passed; else empty. */
        Optional<String> expiryProblem(Instant now) {
            try {
                return Long.parseLong(expiry) <= now.getEpochSecond()
                        ? Optional.of("The shared access signature has expired.") : Optional.empty();
            } catch (NumberFormatException malformed) {
                return Optional.of("The shared access signature's expiry is malformed.");
            }
        }

        /** The expiry, in seconds since the epoch; only once {@link #expiryProblem} has found none. */
        long expiresAt() {
            return Long.parseLong(expiry);
        }
    }

    /**
     * {@code value} percent-decoded, or empty when it holds a malformed escape. A {@code +} stays a {@code +}: in a
     * {@code sig} it is base64, which a client may leave unescaped, not an encoded space.
     */
    private static Optional<String> decode(String value) {
        try {
            return Optional.of(URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8));
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }

    /** The token's fields as sent: {@code sr} is signed in that form, and {@code sig} is URL-encoded base64. */
    private static Map<String, String> fields(String token) {
        Map<String, String> fields = new HashMap<>();
        for (String pair : token.trim().split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0) {
                fields.put(pair.substring(0, equals).trim().toLowerCase(Locale.ROOT), pair.substring(equals + 1));
            }
        }
        return fields;
    }

    /** Whether {@code resource} is the hub itself or something under it, such as {@code {host}/devices/d1}. */
    private static boolean addressesHub(String resource, String hostName, String requestHost) {
        String host = resource.toLowerCase(Locale.ROOT);
        int scheme = host.indexOf("://");
        if (scheme >= 0) {
            host = host.substring(scheme + 3);
        }
        int slash = host.indexOf('/');
        if (slash >= 0) {
            host = host.substring(0, slash);
        }
        host = withoutPort(host);
        return host.equals(hostName.toLowerCase(Locale.ROOT))
                || (requestHost != null && host.equals(requestHost));
    }

    private static String requestHost(AzureRequest req) {
        String host = req.host() != null ? req.host() : req.authority();
        return host == null ? null : withoutPort(host.toLowerCase(Locale.ROOT));
    }

    private static String withoutPort(String host) {
        int colon = host.lastIndexOf(':');
        return colon > 0 && host.indexOf(']') < colon ? host.substring(0, colon) : host;
    }

    /**
     * Which key signed the resource until the expiry with {@code signature}: true for the primary, false for the
     * secondary, empty for neither. The resource is signed as the token carries it, URL-encoded: the documentation
     * asks for it in lower case, and the az CLI signs the host name as the hub answers it, so both forms pass.
     */
    private static Optional<Boolean> signedBy(String primaryKey, String secondaryKey, String encodedResource,
                                              String expiry, String signature) {
        byte[] sent;
        try {
            sent = Base64.getDecoder().decode(signature);
        } catch (IllegalArgumentException notBase64) {
            return Optional.empty();
        }
        // The caller has decoded sr already, so it decodes here too.
        String decoded = decode(encodedResource).orElseThrow();
        List<String> signed = List.of(encodedResource + "\n" + expiry,
                URLEncoder.encode(decoded.toLowerCase(Locale.ROOT), StandardCharsets.UTF_8) + "\n" + expiry);
        if (signed.stream().anyMatch(toSign -> matches(primaryKey, toSign, sent))) {
            return Optional.of(true);
        }
        if (signed.stream().anyMatch(toSign -> matches(secondaryKey, toSign, sent))) {
            return Optional.of(false);
        }
        return Optional.empty();
    }

    private static boolean matches(String base64Key, String toSign, byte[] sent) {
        if (base64Key == null) {
            return false;
        }
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(Base64.getDecoder().decode(base64Key), HMAC));
            return MessageDigest.isEqual(mac.doFinal(toSign.getBytes(StandardCharsets.UTF_8)), sent);
        } catch (GeneralSecurityException | IllegalArgumentException unusableKey) {
            // A stored key that is not base64 signs nothing, so no token matches it.
            return false;
        }
    }
}
