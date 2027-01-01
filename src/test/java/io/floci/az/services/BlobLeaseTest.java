package io.floci.az.services;

import io.floci.az.services.blob.BlobServiceHandler;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/**
 * Blob lease operations (comp=lease): the backplane the Azure Functions host
 * depends on — WebJobs singleton/timer locks and Durable Functions partition
 * leases are all blob leases (see floci-io/floci-az#136).
 */
@QuarkusTest
public class BlobLeaseTest {

    private static final String ACCOUNT = "devstoreaccount1";
    private static final String CONTAINER = "lease-container";
    private static final String BLOB = "lock-blob";

    @Inject
    BlobServiceHandler blobs;

    /**
     * One of each .NET Guid(String) format: N, D, B, P and X, plus the X variants Guid(String) documents: groups
     * shorter than shown, leading zeros, and embedded spaces (its own example).
     */
    static final String[] VALID_PROPOSED_IDS = {
        "0000000000000000000000005800D27C",
        "11111111-2222-3333-4444-555555555555",
        "{11111111-2222-3333-4444-555555555555}",
        "(11111111-2222-3333-4444-555555555555)",
        "{0x11111111,0x2222,0x3333,{0x44,0x44,0x55,0x55,0x55,0x55,0x55,0x55}}",
        "{0x1,0x2,0x3,{0x4,0x4,0x5,0x5,0x5,0x5,0x5,0x5}}",
        "{0x000000001,0x2,0x3,{0x4,0x4,0x5,0x5,0x5,0x5,0x5,0x5}}",
        "{0x1,0x2,0x3,{0x0004,0x4,0x5,0x5,0x5,0x5,0x5,0x5}}",
        "{0xCA761232, 0xED42, 0x11CE, {0xBA, 0xCD, 0x00, 0xAA, 0x00, 0x57, 0xB2, 0x23}}",
    };

    /** Shapes Azure refuses but java.util.UUID.fromString accepted, or that are just wrong. */
    static final String[] MALFORMED_PROPOSED_IDS = {
        "not-a-guid",
        "1-2-3-4-5",
        "000000000000000000000000005800D27",
        "0000000000000000000000005800D27G",
        "1111111-12222-3333-4444-555555555555",
        "{11111111-2222-3333-4444-555555555555",
        "{0x11111111,0x2222,0x3333,{0x44,0x44,0x55,0x55,0x55,0x55,0x55,0x55}}}",
        "{0x111111111,0x2222,0x3333,{0x44,0x44,0x55,0x55,0x55,0x55,0x55,0x55}}",
        "{0x00111111111,0x2222,0x3333,{0x44,0x44,0x55,0x55,0x55,0x55,0x55,0x55}}",
        "{0x,0x2,0x3,{0x4,0x4,0x5,0x5,0x5,0x5,0x5,0x5}}",
        "{1,0x2,0x3,{0x4,0x4,0x5,0x5,0x5,0x5,0x5,0x5}}",
        "{0x1,0x2,0x3,{0x4,0x4,0x5,0x5,0x5,0x5,0x5}}",
        "1111 1111-2222-3333-4444-555555555555",
    };

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER)
            .then().statusCode(201);
        given().body("lock").put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);
    }

    /** Later test classes share this app and expect devstoreaccount1 to keep its hierarchical namespace. */
    @AfterEach
    void restoreHierarchicalNamespace() {
        blobs.removeHierarchicalNamespaceOverride(ACCOUNT);
    }

    private Response leaseOp(String action, String... headers) {
        var spec = given().header("x-ms-lease-action", action);
        for (int i = 0; i + 1 < headers.length; i += 2) {
            spec = spec.header(headers[i], headers[i + 1]);
        }
        return spec.put("/{account}/{container}/{blob}?comp=lease", ACCOUNT, CONTAINER, BLOB);
    }

    private String acquire() {
        Response r = leaseOp("acquire", "x-ms-lease-duration", "-1");
        r.then().statusCode(201);
        return r.header("x-ms-lease-id");
    }

    // ── Lifecycle ────────────────────────────────────────────────────────────

    @Test
    void acquireReturnsLeaseIdAndLocksBlob() {
        Response r = leaseOp("acquire", "x-ms-lease-duration", "-1");
        r.then().statusCode(201);
        assertThat(r.header("x-ms-lease-id"), not(emptyOrNullString()));

        given().head("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .header("x-ms-lease-status", equalTo("locked"))
            .header("x-ms-lease-state", equalTo("leased"))
            .header("x-ms-lease-duration", equalTo("infinite"));
    }

    @Test
    void acquireWithProposedIdReturnsProposedIdAndIsIdempotent() {
        String proposed = "11111111-2222-3333-4444-555555555555";
        leaseOp("acquire", "x-ms-lease-duration", "-1", "x-ms-proposed-lease-id", proposed)
            .then().statusCode(201).header("x-ms-lease-id", equalTo(proposed));

        // Re-acquire with the same proposed id succeeds (the SDK retries this way).
        leaseOp("acquire", "x-ms-lease-duration", "-1", "x-ms-proposed-lease-id", proposed)
            .then().statusCode(201).header("x-ms-lease-id", equalTo(proposed));
    }

    /**
     * Learn's Lease Blob points to .NET's Guid(String) formats for the proposed ID. The Functions host proposes its
     * primary-host lock as 32 digits ("N"); every format is kept exactly as proposed.
     */
    @Test
    void everyGuidStringFormatIsAcceptedAndKeptAsProposed() {
        for (String proposed : VALID_PROPOSED_IDS) {
            leaseOp("acquire", "x-ms-lease-duration", "-1", "x-ms-proposed-lease-id", proposed)
                .then().statusCode(201).header("x-ms-lease-id", equalTo(proposed));
            leaseOp("renew", "x-ms-lease-id", proposed)
                .then().statusCode(200).header("x-ms-lease-id", equalTo(proposed));
            leaseOp("release", "x-ms-lease-id", proposed).then().statusCode(200);
        }
    }

    @Test
    void changeAcceptsAGuidWithoutHyphens() {
        String id = acquire();
        String proposed = "0000000000000000000000005800D27C";
        leaseOp("change", "x-ms-lease-id", id, "x-ms-proposed-lease-id", proposed)
            .then().statusCode(200).header("x-ms-lease-id", equalTo(proposed));
        leaseOp("renew", "x-ms-lease-id", proposed).then().statusCode(200);
    }

    @Test
    void aMalformedProposedIdIsRefusedOnAcquireAndChange() {
        for (String proposed : MALFORMED_PROPOSED_IDS) {
            leaseOp("acquire", "x-ms-lease-duration", "-1", "x-ms-proposed-lease-id", proposed)
                .then().statusCode(400).header("x-ms-error-code", equalTo("InvalidHeaderValue"));
        }
        String id = acquire();
        for (String proposed : MALFORMED_PROPOSED_IDS) {
            leaseOp("change", "x-ms-lease-id", id, "x-ms-proposed-lease-id", proposed)
                .then().statusCode(400).header("x-ms-error-code", equalTo("InvalidHeaderValue"));
        }
        leaseOp("renew", "x-ms-lease-id", id).then().statusCode(200);
    }

    @Test
    void acquireWhenLeasedReturnsLeaseAlreadyPresent() {
        acquire();
        leaseOp("acquire", "x-ms-lease-duration", "-1")
            .then().statusCode(409).header("x-ms-error-code", equalTo("LeaseAlreadyPresent"));
    }

    @Test
    void acquireWithInvalidDurationReturnsInvalidHeaderValue() {
        leaseOp("acquire", "x-ms-lease-duration", "5")
            .then().statusCode(400).header("x-ms-error-code", equalTo("InvalidHeaderValue"));
    }

    @Test
    void acquireOnMissingBlobReturnsBlobNotFound() {
        given().header("x-ms-lease-action", "acquire").header("x-ms-lease-duration", "-1")
            .put("/{account}/{container}/absent?comp=lease", ACCOUNT, CONTAINER)
            .then().statusCode(404).header("x-ms-error-code", equalTo("BlobNotFound"));
    }

    @Test
    void renewWithCorrectIdSucceedsWrongIdConflicts() {
        String id = acquire();
        leaseOp("renew", "x-ms-lease-id", id)
            .then().statusCode(200).header("x-ms-lease-id", equalTo(id));
        leaseOp("renew", "x-ms-lease-id", "99999999-9999-9999-9999-999999999999")
            .then().statusCode(409)
            .header("x-ms-error-code", equalTo("LeaseIdMismatchWithLeaseOperation"));
    }

    /**
     * Live probe 2026-12-17: on an account without a hierarchical namespace, a renew where no lease is held (never
     * leased, or released) is a mismatch, as Azurite answers it.
     */
    @Test
    void renewWithoutALeaseIsAMismatchOnAnAccountWithoutAHierarchicalNamespace() {
        blobs.setHierarchicalNamespaceEnabled(ACCOUNT, false);
        leaseOp("renew", "x-ms-lease-id", "99999999-9999-9999-9999-999999999999")
            .then().statusCode(409)
            .header("x-ms-error-code", equalTo("LeaseIdMismatchWithLeaseOperation"))
            .body(containsString("The lease ID specified did not match the lease ID for the blob."));
        leaseOp("release", "x-ms-lease-id", "99999999-9999-9999-9999-999999999999")
            .then().statusCode(409)
            .header("x-ms-error-code", equalTo("LeaseIdMismatchWithLeaseOperation"));
        String id = acquire();
        leaseOp("release", "x-ms-lease-id", id).then().statusCode(200);
        leaseOp("renew", "x-ms-lease-id", id)
            .then().statusCode(409)
            .header("x-ms-error-code", equalTo("LeaseIdMismatchWithLeaseOperation"));
    }

    /**
     * Live probes 2026-12-13 and 2026-12-17: on an account with a hierarchical namespace (devstoreaccount1 has one),
     * a renew where no lease is held (never leased, or released) is the blob operation's missing lease, 412, and a
     * release there is a mismatch.
     */
    @Test
    void renewWithoutALeaseIsABlobOperationWithNoLeaseAndReleaseIsAMismatch() {
        leaseOp("renew", "x-ms-lease-id", "99999999-9999-9999-9999-999999999999")
            .then().statusCode(412)
            .header("x-ms-error-code", equalTo("LeaseNotPresentWithBlobOperation"));
        leaseOp("release", "x-ms-lease-id", "99999999-9999-9999-9999-999999999999")
            .then().statusCode(409)
            .header("x-ms-error-code", equalTo("LeaseIdMismatchWithLeaseOperation"));
        String id = acquire();
        leaseOp("release", "x-ms-lease-id", id).then().statusCode(200);
        leaseOp("renew", "x-ms-lease-id", id)
            .then().statusCode(412)
            .header("x-ms-error-code", equalTo("LeaseNotPresentWithBlobOperation"));
    }

    /**
     * Live probe 2026-12-17: on an account without a hierarchical namespace, a breaking or broken blob lease answers as
     * a container's does. An acquire with its own ID learns it is breaking, another ID gets LeaseAlreadyPresent, and a
     * renew with another ID is a mismatch.
     */
    @Test
    void aBreakingBlobLeaseAnswersAsAContainerOnAnAccountWithoutAHierarchicalNamespace() {
        blobs.setHierarchicalNamespaceEnabled(ACCOUNT, false);
        String id = acquire();
        leaseOp("break", "x-ms-lease-break-period", "60").then().statusCode(202);
        leaseOp("acquire", "x-ms-lease-duration", "-1", "x-ms-proposed-lease-id", id)
            .then().statusCode(409).header("x-ms-error-code", equalTo("LeaseIsBreakingAndCannotBeAcquired"));
        leaseOp("acquire", "x-ms-lease-duration", "-1")
            .then().statusCode(409).header("x-ms-error-code", equalTo("LeaseAlreadyPresent"));
        leaseOp("renew", "x-ms-lease-id", "99999999-9999-9999-9999-999999999999")
            .then().statusCode(409).header("x-ms-error-code", equalTo("LeaseIdMismatchWithLeaseOperation"));
        leaseOp("renew", "x-ms-lease-id", id)
            .then().statusCode(409).header("x-ms-error-code", equalTo("LeaseIsBrokenAndCannotBeRenewed"));
        leaseOp("break", "x-ms-lease-break-period", "0").then().statusCode(202);
        leaseOp("renew", "x-ms-lease-id", "99999999-9999-9999-9999-999999999999")
            .then().statusCode(409).header("x-ms-error-code", equalTo("LeaseIdMismatchWithLeaseOperation"));
        leaseOp("renew", "x-ms-lease-id", id)
            .then().statusCode(409).header("x-ms-error-code", equalTo("LeaseIsBrokenAndCannotBeRenewed"));
    }

    /**
     * Live probes 2026-12-13 and 2026-12-17: on an account with a hierarchical namespace (devstoreaccount1 has one), a
     * breaking blob lease answers every acquire LeaseAlreadyPresent, its own ID included, and every renew
     * LeaseIsBrokenAndCannotBeRenewed, another ID included.
     */
    @Test
    void aBreakingBlobLeaseRefusesEveryAcquireAndRenewAlike() {
        String id = acquire();
        leaseOp("break", "x-ms-lease-break-period", "60").then().statusCode(202);
        leaseOp("acquire", "x-ms-lease-duration", "-1", "x-ms-proposed-lease-id", id)
            .then().statusCode(409).header("x-ms-error-code", equalTo("LeaseAlreadyPresent"));
        leaseOp("acquire", "x-ms-lease-duration", "-1")
            .then().statusCode(409).header("x-ms-error-code", equalTo("LeaseAlreadyPresent"));
        leaseOp("renew", "x-ms-lease-id", "99999999-9999-9999-9999-999999999999")
            .then().statusCode(409).header("x-ms-error-code", equalTo("LeaseIsBrokenAndCannotBeRenewed"));
        leaseOp("break", "x-ms-lease-break-period", "0").then().statusCode(202);
        leaseOp("renew", "x-ms-lease-id", "99999999-9999-9999-9999-999999999999")
            .then().statusCode(409).header("x-ms-error-code", equalTo("LeaseIsBrokenAndCannotBeRenewed"));
    }

    @Test
    void releaseUnlocksAndAllowsReacquire() {
        String id = acquire();
        leaseOp("release", "x-ms-lease-id", id).then().statusCode(200);

        given().head("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then()
            .header("x-ms-lease-status", equalTo("unlocked"))
            .header("x-ms-lease-state", equalTo("available"));

        Response r = leaseOp("acquire", "x-ms-lease-duration", "-1");
        r.then().statusCode(201);
        assertThat(r.header("x-ms-lease-id"), not(equalTo(id)));
    }

    @Test
    void changeLeaseSwapsToProposedId() {
        String id = acquire();
        String proposed = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";
        leaseOp("change", "x-ms-lease-id", id, "x-ms-proposed-lease-id", proposed)
            .then().statusCode(200).header("x-ms-lease-id", equalTo(proposed));

        // Old id no longer renews; new id does.
        leaseOp("renew", "x-ms-lease-id", id)
            .then().statusCode(409)
            .header("x-ms-error-code", equalTo("LeaseIdMismatchWithLeaseOperation"));
        leaseOp("renew", "x-ms-lease-id", proposed).then().statusCode(200);
    }

    @Test
    void breakLeaseAllowsReacquireAndBlocksRenew() {
        String id = acquire();
        Response broken = leaseOp("break");
        broken.then().statusCode(202);
        assertThat(broken.header("x-ms-lease-time"), equalTo("0"));

        leaseOp("renew", "x-ms-lease-id", id)
            .then().statusCode(409)
            .header("x-ms-error-code", equalTo("LeaseIsBrokenAndCannotBeRenewed"));

        leaseOp("acquire", "x-ms-lease-duration", "-1").then().statusCode(201);
    }

    @Test
    void breakWithoutActiveLeaseReturnsLeaseNotPresent() {
        leaseOp("break")
            .then().statusCode(409)
            .header("x-ms-error-code", equalTo("LeaseNotPresentWithLeaseOperation"));
    }

    // ── Write guards ─────────────────────────────────────────────────────────

    @Test
    void writeToLeasedBlobRequiresLeaseId() {
        String id = acquire();

        given().body("update")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(412).header("x-ms-error-code", equalTo("LeaseIdMissing"));

        given().body("update").header("x-ms-lease-id", "99999999-9999-9999-9999-999999999999")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(412)
            .header("x-ms-error-code", equalTo("LeaseIdMismatchWithBlobOperation"));

        given().body("update").header("x-ms-lease-id", id)
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);
    }

    @Test
    void writeWithLeaseIdWhenNotLeasedReturnsLeaseNotPresent() {
        given().body("update").header("x-ms-lease-id", "99999999-9999-9999-9999-999999999999")
            .put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(412)
            .header("x-ms-error-code", equalTo("LeaseNotPresentWithBlobOperation"));
    }

    @Test
    void setMetadataAndDeleteHonorLeaseGuards() {
        String id = acquire();

        given().header("x-ms-meta-owner", "host-a")
            .put("/{account}/{container}/{blob}?comp=metadata", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(412).header("x-ms-error-code", equalTo("LeaseIdMissing"));

        given().header("x-ms-meta-owner", "host-a").header("x-ms-lease-id", id)
            .put("/{account}/{container}/{blob}?comp=metadata", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(200);

        given().delete("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(412).header("x-ms-error-code", equalTo("LeaseIdMissing"));

        given().header("x-ms-lease-id", id)
            .delete("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(202);

        // Lease dies with the blob: recreate and a fresh acquire must succeed.
        given().body("lock").put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);
        leaseOp("acquire", "x-ms-lease-duration", "-1").then().statusCode(201);
    }

    @Test
    void readsRemainAllowedWhileLeased() {
        acquire();
        given().get("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(200).body(equalTo("lock"));
    }

    @Test
    void containerDeleteSweepsLeaseState() {
        acquire();
        given().delete("/{account}/{container}?restype=container", ACCOUNT, CONTAINER)
            .then().statusCode(202);

        // Recreate container and blob: a stale lease would make this PUT 412.
        given().put("/{account}/{container}?restype=container", ACCOUNT, CONTAINER)
            .then().statusCode(201);
        given().body("lock").put("/{account}/{container}/{blob}", ACCOUNT, CONTAINER, BLOB)
            .then().statusCode(201);
        leaseOp("acquire", "x-ms-lease-duration", "-1").then().statusCode(201);
    }

    // ── Malformed lease headers ──────────────────────────────────────────────

    @Test
    void changeWithoutProposedIdIsRejectedAndLeaseSurvives() {
        String id = acquire();
        leaseOp("change", "x-ms-lease-id", id)
            .then().statusCode(400).header("x-ms-error-code", equalTo("MissingRequiredHeader"));

        // The lease must not be orphaned by the rejected change.
        leaseOp("renew", "x-ms-lease-id", id).then().statusCode(200);
    }

    @Test
    void leaseOpsWithoutLeaseIdHeaderAreRejected() {
        acquire();
        leaseOp("renew")
            .then().statusCode(400).header("x-ms-error-code", equalTo("MissingRequiredHeader"));
        leaseOp("release")
            .then().statusCode(400).header("x-ms-error-code", equalTo("MissingRequiredHeader"));
        leaseOp("change", "x-ms-proposed-lease-id", "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")
            .then().statusCode(400).header("x-ms-error-code", equalTo("MissingRequiredHeader"));
    }

    @Test
    void breakPeriodOutsideRangeIsRejected() {
        String id = acquire();
        leaseOp("break", "x-ms-lease-break-period", "99999")
            .then().statusCode(400).header("x-ms-error-code", equalTo("InvalidHeaderValue"));
        leaseOp("break", "x-ms-lease-break-period", "-1")
            .then().statusCode(400).header("x-ms-error-code", equalTo("InvalidHeaderValue"));

        // Still an active lease after the rejected breaks.
        leaseOp("renew", "x-ms-lease-id", id).then().statusCode(200);
    }

    @Test
    void malformedProposedLeaseIdIsRejected() {
        leaseOp("acquire", "x-ms-lease-duration", "-1", "x-ms-proposed-lease-id", "not-a-guid")
            .then().statusCode(400).header("x-ms-error-code", equalTo("InvalidHeaderValue"));

        String id = acquire();
        leaseOp("change", "x-ms-lease-id", id, "x-ms-proposed-lease-id", "not-a-guid")
            .then().statusCode(400).header("x-ms-error-code", equalTo("InvalidHeaderValue"));
    }
}
