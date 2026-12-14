package io.floci.az.testing;

import io.floci.az.services.entra.EntraStore;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import static io.restassured.RestAssured.given;

/**
 * Credentials the storage access tests sign by hand: HMACs over the development account key, account SAS tokens
 * and Bearer tokens from the emulator's Entra.
 */
public final class StorageSigning {

    public static final String ACCOUNT = "devstoreaccount1";
    public static final String DEV_KEY =
            "Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==";
    /** A well-formed key that is not one of the account's. */
    public static final String OTHER_KEY = Base64.getEncoder().encodeToString(new byte[64]);

    private StorageSigning() {
    }

    /** The base64 HMAC-SHA256 of {@code value} under the base64 {@code key}. */
    public static String hmac(String key, String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(Base64.getDecoder().decode(key), "HmacSHA256"));
            return Base64.getEncoder().encodeToString(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** The current time as an {@code x-ms-date} header value. */
    public static String now() {
        return DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.now().atOffset(ZoneOffset.UTC));
    }

    /** An ISO 8601 time {@code seconds} from now, to the second, as SAS start and expiry fields carry it. */
    public static String inSeconds(long seconds) {
        return Instant.now().plusSeconds(seconds).truncatedTo(ChronoUnit.SECONDS).toString();
    }

    /** A client credentials token from the emulator's Entra for {@code resource}. */
    public static String tokenFor(String resource) {
        return given().formParam("grant_type", "client_credentials")
                .formParam("client_id", EntraStore.DEV_CLIENT_ID)
                .formParam("client_secret", EntraStore.DEV_CLIENT_SECRET)
                .formParam("scope", resource + "/.default")
                .when().post("/00000000-0000-0000-0000-000000000002/oauth2/v2.0/token")
                .then().statusCode(200).extract().path("access_token");
    }

    /** An account SAS fluent builder over the development account, valid for an hour with every field else unset. */
    public static AccountSas accountSas(String services, String resourceTypes, String permissions) {
        return new AccountSas(services, resourceTypes, permissions);
    }

    /** An account SAS (Create an account SAS); empty fields are left out of the query and signed as empty. */
    public static final class AccountSas {
        private final String services;
        private final String resourceTypes;
        private final String permissions;
        private String version = "2022-11-02";
        private String start = "";
        private String expiry = inSeconds(3600);
        private String protocol = "";

        private AccountSas(String services, String resourceTypes, String permissions) {
            this.services = services;
            this.resourceTypes = resourceTypes;
            this.permissions = permissions;
        }

        public AccountSas version(String value) {
            version = value;
            return this;
        }

        public AccountSas start(String value) {
            start = value;
            return this;
        }

        public AccountSas expiry(String value) {
            expiry = value;
            return this;
        }

        /** The signed protocol ({@code spr}): {@code https} or {@code https,http}. */
        public AccountSas protocol(String value) {
            protocol = value;
            return this;
        }

        /** The SAS as query parameters, signed with the account key. */
        public Map<String, String> query() {
            return query(DEV_KEY);
        }

        /** The SAS as query parameters, signed with {@code key}. */
        public Map<String, String> query(String key) {
            StringBuilder fields = new StringBuilder();
            for (String field : new String[] {ACCOUNT, permissions, services, resourceTypes, start, expiry, "",
                    protocol, version}) {
                fields.append(field).append('\n');
            }
            if (version.compareTo("2020-12-06") >= 0) {
                fields.append('\n');
            }
            Map<String, String> query = new HashMap<>();
            query.put("sv", version);
            query.put("ss", services);
            query.put("srt", resourceTypes);
            query.put("sp", permissions);
            query.put("st", start);
            query.put("se", expiry);
            query.put("spr", protocol);
            query.values().removeIf(String::isEmpty);
            query.put("sig", hmac(key, fields.toString()));
            return query;
        }
    }
}
