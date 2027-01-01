package io.floci.az.services;

import io.floci.az.services.blob.BlobDeleteRetention;
import io.floci.az.services.blob.BlobServiceHandler;
import io.floci.az.testing.StorageSigning;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class BlobServiceSasTest {
    private static final String KEY = "Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==";
    private static final String BASE = "/devstoreaccount1/service-sas";

    @Inject
    BlobServiceHandler blobHandler;

    @BeforeEach
    void setup() {
        given().post("/_floci/state/reset").then().statusCode(200);
        given().put(BASE + "?restype=container").then().statusCode(201);
        given().header("x-ms-blob-type", "BlockBlob").body("original")
                .put(BASE + "/file").then().statusCode(201);
    }

    @Test
    void serviceSasReadsAndCreatesBlobsAcrossSigningVersions() throws Exception {
        for (String version : new String[] {"2018-11-09", "2020-02-10", "2020-12-06", "2026-04-06"}) {
            given().queryParams(sas("r", "b", "file", version)).get(BASE + "/file")
                    .then().statusCode(200).body(equalTo("original"));
            given().queryParams(sas("cw", "b", version, version))
                    .header("x-ms-blob-type", "BlockBlob").body("uploaded")
                    .put(BASE + "/" + version).then().statusCode(201);
        }
    }

    @Test
    void serviceSasOverridesResponseHeadersOnRead() throws Exception {
        var sas = sas("r", "b", "file", "2020-12-06", Map.of(
                "rscc", "no-store",
                "rscd", "attachment; filename=\"report.txt\"",
                "rsce", "identity",
                "rscl", "fr",
                "rsct", "text/csv"));
        for (var response : List.of(
                given().queryParams(sas).get(BASE + "/file"),
                given().queryParams(sas).head(BASE + "/file"))) {
            response.then().statusCode(200)
                    .header("Cache-Control", "no-store")
                    .header("Content-Disposition", "attachment; filename=\"report.txt\"")
                    .header("Content-Encoding", "identity")
                    .header("Content-Language", "fr")
                    .header("Content-Type", Matchers.startsWith("text/csv"));
        }

        given().queryParams(sas("r", "b", "file", "2020-12-06")).get(BASE + "/file")
                .then().statusCode(200).header("Content-Disposition", Matchers.nullValue());
    }

    @Test
    void serviceSasOverridesReplaceStoredResponseHeaders() throws Exception {
        given().header("x-ms-blob-type", "BlockBlob")
                .header("x-ms-blob-cache-control", "max-age=60")
                .header("x-ms-blob-content-disposition", "inline")
                .header("x-ms-blob-content-encoding", "br")
                .header("x-ms-blob-content-language", "en")
                .body("original").put(BASE + "/file").then().statusCode(201);
        var sas = sas("r", "b", "file", "2020-12-06", Map.of(
                "rscc", "no-store",
                "rscd", "attachment; filename=\"report.txt\"",
                "rsce", "identity",
                "rscl", "fr"));
        for (var response : List.of(
                given().queryParams(sas).get(BASE + "/file"),
                given().queryParams(sas).head(BASE + "/file"))) {
            response.then().statusCode(200)
                    .header("Cache-Control", "no-store")
                    .header("Content-Disposition", "attachment; filename=\"report.txt\"")
                    .header("Content-Encoding", "identity")
                    .header("Content-Language", "fr");
        }

        given().queryParams(sas("r", "b", "file", "2020-12-06")).head(BASE + "/file")
                .then().statusCode(200)
                .header("Cache-Control", "max-age=60")
                .header("Content-Disposition", "inline")
                .header("Content-Encoding", "br")
                .header("Content-Language", "en");
    }

    @Test
    void containerSasReadsChildrenAndLists() throws Exception {
        var sas = sas("rl", "c", null, "2020-12-06");
        given().queryParams(sas).get(BASE + "/file").then().statusCode(200);
        given().queryParams(sas).queryParam("restype", "container").queryParam("comp", "list")
                .get(BASE).then().statusCode(200);
    }

    @Test
    void rejectsWrongSignatureResourceAndPermissions() throws Exception {
        var sas = sas("r", "b", "file", "2020-12-06");
        given().queryParams(sas).get(BASE + "/another").then().statusCode(403);
        given().queryParams(sas).body("overwrite").put(BASE + "/file").then()
                .statusCode(403).body(Matchers.containsString("AuthorizationPermissionMismatch"));
        sas.put("sig", "invalid");
        given().queryParams(sas).get(BASE + "/file").then().statusCode(403);
    }

    @Test
    void directoryServiceSasScopesDescendantsAndListing() throws Exception {
        for (String path : new String[] {"dir/file", "dir/sub/leaf", "sibling/file", "directory/file"}) {
            given().header("x-ms-blob-type", "BlockBlob").body(path)
                    .put(BASE + "/" + path).then().statusCode(201);
        }
        var sas = sas("rl", "d", "dir", "2020-02-10");
        sas.put("sdd", "1");
        for (String path : new String[] {"dir/file", "dir/sub/leaf"}) {
            given().queryParams(sas).get(BASE + "/" + path).then().statusCode(200).body(equalTo(path));
        }
        given().header("Host", "devstoreaccount1.dfs.core.windows.net")
                .queryParams(sas).queryParam("resource", "filesystem").queryParam("recursive", "true")
                .queryParam("directory", "dir").get("/service-sas").then().statusCode(200)
                .body("paths.name", Matchers.containsInAnyOrder("dir/file", "dir/sub/leaf"));
        for (String path : new String[] {"sibling/file", "directory/file", "file"}) {
            given().queryParams(sas).get(BASE + "/" + path).then().statusCode(403);
        }
        given().header("Host", "devstoreaccount1.dfs.core.windows.net")
                .queryParams(sas).queryParam("resource", "filesystem").queryParam("recursive", "true")
                .get("/service-sas").then().statusCode(403);
    }

    @Test
    void directoryServiceSasRequiresDepthAndSupportedVersion() throws Exception {
        var missingDepth = sas("l", "d", "dir", "2020-02-10");
        given().header("Host", "devstoreaccount1.dfs.core.windows.net")
                .queryParams(missingDepth).queryParam("resource", "filesystem")
                .queryParam("directory", "dir").get("/service-sas").then().statusCode(403);
        var oldVersion = sas("l", "d", "dir", "2018-11-09");
        oldVersion.put("sdd", "1");
        given().header("Host", "devstoreaccount1.dfs.core.windows.net")
                .queryParams(oldVersion).queryParam("resource", "filesystem")
                .queryParam("directory", "dir").get("/service-sas").then().statusCode(403);
    }

    @Test
    void serviceSasAcceptsDateOnlyStartAndExpiryAsMidnightUtc() throws Exception {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        given().queryParams(sas("r", "b", "file", "2020-12-06",
                        Map.of("st", today.toString(), "se", today.plusDays(1).toString())))
                .get(BASE + "/file").then().statusCode(200).body(equalTo("original"));
        given().queryParams(sas("r", "b", "file", "2020-12-06", Map.of("se", today.toString())))
                .get(BASE + "/file").then().statusCode(403);
        given().queryParams(sas("r", "b", "file", "2020-12-06",
                        Map.of("st", today.plusDays(1).toString(), "se", today.plusDays(2).toString())))
                .get(BASE + "/file").then().statusCode(403);
    }

    @Test
    void incompleteDelegationTokenCannotFallBackToServiceSigning() throws Exception {
        var sas = sas("r", "b", "file", "2020-12-06");
        sas.put("sktid", "incomplete-delegation");
        given().queryParams(sas).get(BASE + "/file").then().statusCode(403);
    }

    @Test
    void aVersionSasReachesOnlyTheVersionItSigns() throws Exception {
        blobHandler.setVersioningEnabled("devstoreaccount1", true);
        String signed = put("one");
        String other = put("two");
        String live = put("three");
        String snapshot = given().put(BASE + "/file?comp=snapshot").then().statusCode(201)
                .extract().header("x-ms-snapshot");
        Map<String, String> read = versionSas("r", signed);
        Map<String, String> delete = versionSas("dx", signed);

        given().queryParams(read).get(BASE + "/file").then().statusCode(200).body(equalTo("one"));
        given().queryParams(read).queryParam("snapshot", snapshot).get(BASE + "/file").then().statusCode(400);
        given().queryParams(delete).queryParam("snapshot", snapshot).delete(BASE + "/file").then().statusCode(400);
        given().queryParams(delete).header("Host", "devstoreaccount1.dfs.core.windows.net")
                .delete("/service-sas/file").then().statusCode(400);
        String batch = "--b\r\nContent-Type: application/http\r\nContent-Transfer-Encoding: binary\r\nContent-ID: 1\r\n\r\n"
                + "DELETE /devstoreaccount1/service-sas/file?versionid=" + other + " HTTP/1.1\r\n"
                + "Content-Length: 0\r\n\r\n\r\n--b--\r\n";
        String answer = given().queryParams(delete).header("Content-Type", "multipart/mixed; boundary=b")
                .body(batch.getBytes(StandardCharsets.UTF_8)).post(BASE + "?restype=container&comp=batch")
                .then().statusCode(202).extract().asString();
        assertTrue(answer.contains("HTTP/1.1 403"), answer);

        for (String kept : List.of("versionid=" + other, "versionid=" + live, "snapshot=" + snapshot)) {
            given().get(BASE + "/file?" + kept).then().statusCode(200);
        }
        given().queryParams(delete).delete(BASE + "/file").then().statusCode(202);
        given().get(BASE + "/file?versionid=" + signed).then().statusCode(404);
    }

    @Test
    void deleteVersionPermissionDeletesNoContainer() throws Exception {
        given().queryParams(sas("x", "c", null, "2020-12-06")).queryParam("versionid", "any")
                .delete(BASE + "?restype=container").then().statusCode(403);
    }

    @Test
    void undeleteNeedsWriteOnTheContainer() throws Exception {
        softDelete();
        put("one");
        given().delete(BASE + "/file").then().statusCode(202);
        String undelete = BASE + "/file?comp=undelete";

        given().queryParams(sas("w", "b", "file", "2020-12-06")).put(undelete).then().statusCode(403);
        given().queryParams(sas("rd", "c", null, "2020-12-06")).put(undelete).then().statusCode(403);
        given().queryParams(StorageSigning.accountSas("b", "o", "w").query()).put(undelete).then().statusCode(403);
        given().queryParams(StorageSigning.accountSas("b", "c", "w").query()).put(undelete).then().statusCode(200);
        given().header("x-ms-delete-snapshots", "include").delete(BASE + "/file").then().statusCode(202);
        given().queryParams(sas("w", "c", null, "2020-12-06")).put(undelete).then().statusCode(200);
        given().get(BASE + "/file").then().statusCode(200).body(equalTo("one"));
    }

    @Test
    void permanentDeleteNeedsItsOwnPermission() throws Exception {
        softDelete();
        blobHandler.setVersioningEnabled("devstoreaccount1", true);
        String version = put("one");
        put("two");
        given().delete(BASE + "/file?versionid=" + version).then().statusCode(202);
        String permanentDelete = BASE + "/file?deletetype=permanent&versionid=" + version;

        given().queryParams(sas("xd", "c", null, "2020-12-06")).delete(permanentDelete).then().statusCode(403)
                .body(Matchers.containsString("AuthorizationPermissionMismatch"));
        given().queryParams(sas("y", "c", null, "2020-12-06")).delete(permanentDelete).then().statusCode(202)
                .header("x-ms-delete-type-permanent", "true");
    }

    private void softDelete() {
        blobHandler.setHierarchicalNamespaceEnabled("devstoreaccount1", false);
        blobHandler.setDeleteRetention("devstoreaccount1", new BlobDeleteRetention(true, 7, true));
    }

    private static String put(String content) {
        return given().header("x-ms-blob-type", "BlockBlob").body(content).put(BASE + "/file")
                .then().statusCode(201).extract().header("x-ms-version-id");
    }

    private Map<String, String> versionSas(String permissions, String versionId) throws Exception {
        return sas(permissions, "bv", "file", "2020-12-06", Map.of("versionid", versionId));
    }

    private Map<String, String> sas(String permissions, String resource, String path, String version) throws Exception {
        return sas(permissions, resource, path, version, Map.of());
    }

    private Map<String, String> sas(String permissions, String resource, String path, String version,
                                    Map<String, String> overrides) throws Exception {
        String start = overrides.getOrDefault("st", "");
        String expiry = overrides.getOrDefault("se", Instant.now().plusSeconds(3600).toString());
        String canonical = "/blob/devstoreaccount1/service-sas" + (path == null ? "" : "/" + path);
        String fields = permissions + "\n" + start + "\n" + expiry + "\n" + canonical + "\n\n\n\n" + version
                + "\n" + resource + "\n" + overrides.getOrDefault("versionid", "");
        if (version.compareTo("2020-12-06") >= 0) {
            fields += "\n";
        }
        fields += "\n" + overrides.getOrDefault("rscc", "") + "\n" + overrides.getOrDefault("rscd", "")
                + "\n" + overrides.getOrDefault("rsce", "") + "\n" + overrides.getOrDefault("rscl", "")
                + "\n" + overrides.getOrDefault("rsct", "");
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(Base64.getDecoder().decode(KEY), "HmacSHA256"));
        var query = new LinkedHashMap<>(Map.of("sv", version, "sp", permissions, "sr", resource, "se", expiry));
        query.putAll(overrides);
        query.put("sig", Base64.getEncoder().encodeToString(mac.doFinal(fields.getBytes(StandardCharsets.UTF_8))));
        return query;
    }
}
