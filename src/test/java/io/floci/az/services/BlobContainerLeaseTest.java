package io.floci.az.services;

import io.floci.az.testing.StorageSigning;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.emptyOrNullString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/**
 * Lease Container ({@code PUT ?restype=container&comp=lease}) and how a container lease guards Delete Container and
 * the optional {@code x-ms-lease-id} of the other container operations, per Microsoft Learn "Lease Container".
 */
@QuarkusTest
class BlobContainerLeaseTest {

    private static final String ACCOUNT = "/devstoreaccount1/";
    private static final String CONTAINER = "lease-c";
    private static final String BASE = ACCOUNT + CONTAINER;
    private static final String PROPS = BASE + "?restype=container";
    private static final String ACL = BASE + "?restype=container&comp=acl";

    @BeforeEach
    void setup() {
        given().post("/_admin/reset").then().statusCode(204);
        given().put(PROPS).then().statusCode(201);
    }

    @Test
    void acquireInfiniteReturnsALeaseIdAndThePropertiesShowItLeased() {
        lease(CONTAINER, "acquire", "x-ms-lease-duration", "-1").then().statusCode(201)
                .header("x-ms-lease-id", not(emptyOrNullString()))
                .header("ETag", not(emptyOrNullString()))
                .header("Last-Modified", not(emptyOrNullString()));

        given().get(PROPS).then().statusCode(200)
                .header("x-ms-lease-status", "locked")
                .header("x-ms-lease-state", "leased")
                .header("x-ms-lease-duration", "infinite");
    }

    @Test
    void acquireFixedAtBothEndsOfTheRangeIsAFixedLease() {
        lease(CONTAINER, "acquire", "x-ms-lease-duration", "15").then().statusCode(201);
        given().get(PROPS).then().statusCode(200)
                .header("x-ms-lease-state", "leased")
                .header("x-ms-lease-duration", "fixed");

        given().put(ACCOUNT + "lease-60?restype=container").then().statusCode(201);
        lease("lease-60", "acquire", "x-ms-lease-duration", "60").then().statusCode(201);
        given().get(ACCOUNT + "lease-60?restype=container").then().statusCode(200)
                .header("x-ms-lease-status", "locked")
                .header("x-ms-lease-duration", "fixed");
    }

    @Test
    void acquireWithAProposedIdUsesIt() {
        String proposed = UUID.randomUUID().toString();
        lease(CONTAINER, "acquire", "x-ms-lease-duration", "-1", "x-ms-proposed-lease-id", proposed)
                .then().statusCode(201).header("x-ms-lease-id", equalTo(proposed));
    }

    @Test
    void containerLeasesTakeEveryGuidStringFormatAndRefuseMalformedIds() {
        for (String proposed : BlobLeaseTest.VALID_PROPOSED_IDS) {
            lease(CONTAINER, "acquire", "x-ms-lease-duration", "-1", "x-ms-proposed-lease-id", proposed)
                    .then().statusCode(201).header("x-ms-lease-id", equalTo(proposed));
            lease(CONTAINER, "release", "x-ms-lease-id", proposed).then().statusCode(200);
        }
        for (String proposed : BlobLeaseTest.MALFORMED_PROPOSED_IDS) {
            lease(CONTAINER, "acquire", "x-ms-lease-duration", "-1", "x-ms-proposed-lease-id", proposed)
                    .then().statusCode(400).header("x-ms-error-code", "InvalidHeaderValue");
        }
        given().get(PROPS).then().header("x-ms-lease-state", "available");
    }

    @Test
    void acquireOnALeasedContainerIsAConflict() {
        acquire(CONTAINER, "-1");

        lease(CONTAINER, "acquire", "x-ms-lease-duration", "-1").then().statusCode(409)
                .header("x-ms-error-code", "LeaseAlreadyPresent");
    }

    @Test
    void aDurationOutsideFifteenToSixtyOrNotANumberIsRefused() {
        for (String duration : new String[] {"5", "14", "61", "0", "abc"}) {
            lease(CONTAINER, "acquire", "x-ms-lease-duration", duration).then().statusCode(400)
                    .header("x-ms-error-code", "InvalidHeaderValue");
        }
        given().get(PROPS).then().header("x-ms-lease-state", "available");
    }

    @Test
    void acquireWithoutADurationIsRefused() {
        lease(CONTAINER, "acquire").then().statusCode(400)
                .header("x-ms-error-code", "MissingRequiredHeader");
        given().get(PROPS).then().header("x-ms-lease-state", "available");
    }

    @Test
    void anUnknownLeaseActionIsRefused() {
        lease(CONTAINER, "steal").then().statusCode(400);
    }

    @Test
    void renewWithTheRightIdKeepsTheLeaseAndAWrongIdIsAConflict() {
        String id = acquire(CONTAINER, "15");

        lease(CONTAINER, "renew", "x-ms-lease-id", id).then().statusCode(200)
                .header("x-ms-lease-id", equalTo(id));
        lease(CONTAINER, "renew", "x-ms-lease-id", otherId()).then().statusCode(409)
                .header("x-ms-error-code", "LeaseIdMismatchWithLeaseOperation");
        given().get(PROPS).then().header("x-ms-lease-state", "leased");
    }

    @Test
    void leaseErrorsNameTheContainer() {
        lease(CONTAINER, "renew", "x-ms-lease-id", otherId()).then().statusCode(409)
                .header("x-ms-error-code", "LeaseIdMismatchWithLeaseOperation")
                .body(containsString("did not match the lease ID for the container."));
        lease(CONTAINER, "break").then().statusCode(409)
                .body(containsString("There is currently no lease on the container."));

        acquire(CONTAINER, "-1");
        lease(CONTAINER, "release", "x-ms-lease-id", otherId()).then().statusCode(409)
                .header("x-ms-error-code", "LeaseIdMismatchWithLeaseOperation")
                .body(containsString("The lease ID specified did not match the lease ID for the container."));
    }

    @Test
    void changeMovesTheLeaseToTheProposedId() {
        String id = acquire(CONTAINER, "-1");
        String proposed = UUID.randomUUID().toString();

        lease(CONTAINER, "change", "x-ms-lease-id", otherId(), "x-ms-proposed-lease-id", proposed)
                .then().statusCode(409).header("x-ms-error-code", "LeaseIdMismatchWithLeaseOperation");
        lease(CONTAINER, "change", "x-ms-lease-id", id, "x-ms-proposed-lease-id", proposed)
                .then().statusCode(200).header("x-ms-lease-id", equalTo(proposed));

        lease(CONTAINER, "renew", "x-ms-lease-id", id).then().statusCode(409)
                .header("x-ms-error-code", "LeaseIdMismatchWithLeaseOperation");
        given().header("x-ms-lease-id", id).delete(PROPS).then().statusCode(412)
                .header("x-ms-error-code", "LeaseIdMismatchWithContainerOperation");
        lease(CONTAINER, "renew", "x-ms-lease-id", proposed).then().statusCode(200);
    }

    @Test
    void aRetriedChangeToTheCurrentIdSucceeds() {
        String id = acquire(CONTAINER, "-1");
        String proposed = UUID.randomUUID().toString();
        lease(CONTAINER, "change", "x-ms-lease-id", id, "x-ms-proposed-lease-id", proposed)
                .then().statusCode(200).header("x-ms-lease-id", equalTo(proposed));

        // The retry still names the old ID; the lease already has the proposed one.
        lease(CONTAINER, "change", "x-ms-lease-id", id, "x-ms-proposed-lease-id", proposed)
                .then().statusCode(200).header("x-ms-lease-id", equalTo(proposed));
        lease(CONTAINER, "renew", "x-ms-lease-id", proposed).then().statusCode(200);
    }

    @Test
    void releaseWithAWrongIdIsAConflictAndWithTheRightIdFreesTheContainer() {
        String id = acquire(CONTAINER, "-1");

        lease(CONTAINER, "release", "x-ms-lease-id", otherId()).then().statusCode(409)
                .header("x-ms-error-code", "LeaseIdMismatchWithLeaseOperation");
        lease(CONTAINER, "release", "x-ms-lease-id", id).then().statusCode(200);

        given().get(PROPS).then().statusCode(200)
                .header("x-ms-lease-status", "unlocked")
                .header("x-ms-lease-state", "available")
                .header("x-ms-lease-duration", nullValue());
        acquire(CONTAINER, "-1");
    }

    @Test
    void breakingAnInfiniteLeaseBreaksItAtOnce() {
        acquire(CONTAINER, "-1");

        lease(CONTAINER, "break").then().statusCode(202)
                .header("x-ms-lease-time", "0");

        given().get(PROPS).then().statusCode(200)
                .header("x-ms-lease-status", "unlocked")
                .header("x-ms-lease-state", "broken")
                .header("x-ms-lease-duration", nullValue());
        given().delete(PROPS).then().statusCode(202);
    }

    @Test
    void breakingAFixedLeaseLeavesItBreakingUntilItsTermEnds() {
        acquire(CONTAINER, "60");

        lease(CONTAINER, "break").then().statusCode(202)
                .header("x-ms-lease-time", matchesPattern("[1-9]|[1-5][0-9]|60"));

        given().get(PROPS).then().statusCode(200)
                .header("x-ms-lease-status", "locked")
                .header("x-ms-lease-state", "breaking")
                .header("x-ms-lease-duration", nullValue());
        given().delete(PROPS).then().statusCode(412)
                .header("x-ms-error-code", "LeaseIdMissing");
    }

    @Test
    void breakWithAZeroPeriodBreaksAFixedLeaseNow() {
        acquire(CONTAINER, "60");

        lease(CONTAINER, "break", "x-ms-lease-break-period", "0").then().statusCode(202)
                .header("x-ms-lease-time", "0");

        given().get(PROPS).then().header("x-ms-lease-state", "broken");
        acquire(CONTAINER, "-1");
    }

    /**
     * A container {@code comp} the Blob service does not have is {@code 400 InvalidQueryParameterValue}, for a key and
     * an account SAS alike; one it has that floci-az does not implement stays {@code 501} (live probe 2026-12-13).
     */
    @Test
    void anUnknownContainerCompIsAnInvalidQueryParameter() {
        given().get(BASE + "?restype=container&comp=foo").then().statusCode(400)
                .header("x-ms-error-code", "InvalidQueryParameterValue")
                .body(containsString("<QueryParameterName>comp</QueryParameterName>"))
                .body(containsString("<QueryParameterValue>foo</QueryParameterValue>"));
        given().queryParams(StorageSigning.accountSas("b", "sco", "rwdl").query())
                .get(BASE + "?restype=container&comp=foo").then().statusCode(400)
                .header("x-ms-error-code", "InvalidQueryParameterValue");
        given().put(BASE + "?restype=container&comp=undelete").then().statusCode(501);
    }

    /**
     * With no lease held, after a release or never taken, a renew and a release of a container are mismatches (live
     * probe 2026-12-13).
     */
    @Test
    void renewingAReleasedLeaseIsALeaseIdMismatch() {
        lease(CONTAINER, "release", "x-ms-lease-id", "99999999-9999-9999-9999-999999999999").then().statusCode(409)
                .header("x-ms-error-code", "LeaseIdMismatchWithLeaseOperation");
        String id = acquire(CONTAINER, "-1");
        lease(CONTAINER, "release", "x-ms-lease-id", id).then().statusCode(200);
        lease(CONTAINER, "renew", "x-ms-lease-id", id).then().statusCode(409)
                .header("x-ms-error-code", "LeaseIdMismatchWithLeaseOperation");
        lease(CONTAINER, "release", "x-ms-lease-id", id).then().statusCode(409)
                .header("x-ms-error-code", "LeaseIdMismatchWithLeaseOperation");
    }

    /** Live probe 2026-12-13: another ID gets LeaseAlreadyPresent; only the breaking lease's own ID learns it breaks. */
    @Test
    void acquireDuringABreakIsAConflict() {
        String id = acquire(CONTAINER, "60");
        lease(CONTAINER, "break", "x-ms-lease-break-period", "30").then().statusCode(202);

        lease(CONTAINER, "acquire", "x-ms-lease-duration", "-1").then().statusCode(409)
                .header("x-ms-error-code", "LeaseAlreadyPresent");
        lease(CONTAINER, "acquire", "x-ms-lease-duration", "-1", "x-ms-proposed-lease-id", id).then().statusCode(409)
                .header("x-ms-error-code", "LeaseIsBreakingAndCannotBeAcquired");
        given().get(PROPS).then().statusCode(200).header("x-ms-lease-state", "breaking");
    }

    @Test
    void changeDuringABreakIsAConflict() {
        String id = acquire(CONTAINER, "60");
        lease(CONTAINER, "break", "x-ms-lease-break-period", "30").then().statusCode(202);

        lease(CONTAINER, "change", "x-ms-lease-id", id, "x-ms-proposed-lease-id", otherId()).then().statusCode(409)
                .header("x-ms-error-code", "LeaseIsBreakingAndCannotBeChanged");
        lease(CONTAINER, "change", "x-ms-lease-id", otherId(), "x-ms-proposed-lease-id", otherId())
                .then().statusCode(409).header("x-ms-error-code", "LeaseIdMismatchWithLeaseOperation");
    }

    @Test
    void breakingABrokenLeaseSucceedsAndLeavesItBroken() {
        acquire(CONTAINER, "-1");
        lease(CONTAINER, "break").then().statusCode(202).header("x-ms-lease-time", "0");

        lease(CONTAINER, "break").then().statusCode(202).header("x-ms-lease-time", "0");
        lease(CONTAINER, "break", "x-ms-lease-break-period", "30").then().statusCode(202)
                .header("x-ms-lease-time", "0");
        given().get(PROPS).then().statusCode(200).header("x-ms-lease-state", "broken");
    }

    @Test
    void aSecondBreakWithAShorterPeriodShortensTheBreak() {
        acquire(CONTAINER, "60");
        lease(CONTAINER, "break", "x-ms-lease-break-period", "30").then().statusCode(202);

        lease(CONTAINER, "break").then().statusCode(202)
                .header("x-ms-lease-time", matchesPattern("2[0-9]|30"));
        given().get(PROPS).then().statusCode(200).header("x-ms-lease-state", "breaking");

        lease(CONTAINER, "break", "x-ms-lease-break-period", "0").then().statusCode(202)
                .header("x-ms-lease-time", "0");
        given().get(PROPS).then().statusCode(200).header("x-ms-lease-state", "broken");
        given().delete(PROPS).then().statusCode(202);
    }

    @Test
    void aSecondBreakWithoutAPeriodKeepsTheBreakOfAnInfiniteLease() {
        acquire(CONTAINER, "-1");
        lease(CONTAINER, "break", "x-ms-lease-break-period", "30").then().statusCode(202);

        lease(CONTAINER, "break").then().statusCode(202)
                .header("x-ms-lease-time", matchesPattern("2[0-9]|30"));
        given().get(PROPS).then().statusCode(200).header("x-ms-lease-state", "breaking");
        given().delete(PROPS).then().statusCode(412).header("x-ms-error-code", "LeaseIdMissing");
    }

    @Test
    void deletingALeasedContainerNeedsItsLeaseId() {
        String id = acquire(CONTAINER, "-1");

        given().delete(PROPS).then().statusCode(412)
                .header("x-ms-error-code", "LeaseIdMissing");
        given().header("x-ms-lease-id", otherId()).delete(PROPS).then().statusCode(412)
                .header("x-ms-error-code", "LeaseIdMismatchWithContainerOperation");
        given().get(PROPS).then().statusCode(200);

        given().header("x-ms-lease-id", id).delete(PROPS).then().statusCode(202);

        given().get(PROPS).then().statusCode(404)
                .header("x-ms-error-code", "ContainerNotFound");
    }

    @Test
    void aDataLakeFilesystemDeleteIsRefusedWhileTheContainerIsLeased() {
        acquire(CONTAINER, "-1");

        deleteFilesystem().then().statusCode(412)
                .header("x-ms-error-code", "LeaseIdMissing")
                .body("error.code", equalTo("LeaseIdMissing"))
                .body("error.message", startsWith(
                        "There is currently a lease on the container and no lease ID was specified in the request."));
        given().get(PROPS).then().statusCode(200).header("x-ms-lease-state", "leased");
    }

    @Test
    void aDataLakeFilesystemDeleteIsRefusedWhileTheLeaseIsBreaking() {
        acquire(CONTAINER, "60");
        lease(CONTAINER, "break").then().statusCode(202);

        deleteFilesystem().then().statusCode(412).header("x-ms-error-code", "LeaseIdMissing");
        given().get(PROPS).then().statusCode(200);
    }

    @Test
    void aDataLakeFilesystemDeleteGoesAheadOnceTheLeaseIsBrokenAndDropsIt() {
        acquire(CONTAINER, "-1");
        lease(CONTAINER, "break", "x-ms-lease-break-period", "0").then().statusCode(202);

        deleteFilesystem().then().statusCode(202);

        given().get(PROPS).then().statusCode(404);
        given().put(PROPS).then().statusCode(201);
        given().get(PROPS).then().statusCode(200).header("x-ms-lease-state", "available");
    }

    @Test
    void deletingAnUnleasedContainerWithALeaseIdIsRefused() {
        given().header("x-ms-lease-id", otherId()).delete(PROPS).then().statusCode(412)
                .header("x-ms-error-code", "LeaseNotPresentWithContainerOperation");

        given().get(PROPS).then().statusCode(200);
    }

    @Test
    void deletingAMissingContainerIsNotFound() {
        given().delete(ACCOUNT + "missing?restype=container").then().statusCode(404)
                .header("x-ms-error-code", "ContainerNotFound");
        given().header("x-ms-lease-id", otherId()).delete(ACCOUNT + "missing?restype=container")
                .then().statusCode(404).header("x-ms-error-code", "ContainerNotFound");
    }

    @Test
    void theAclAndPropertiesOfALeasedContainerCheckALeaseIdOnlyWhenOneIsGiven() {
        String id = acquire(CONTAINER, "-1");

        given().header("x-ms-lease-id", otherId()).put(ACL).then().statusCode(412)
                .header("x-ms-error-code", "LeaseIdMismatchWithContainerOperation");
        given().put(ACL).then().statusCode(200);
        given().header("x-ms-lease-id", id).put(ACL).then().statusCode(200);

        given().header("x-ms-lease-id", otherId()).get(ACL).then().statusCode(412)
                .header("x-ms-error-code", "LeaseIdMismatchWithContainerOperation");
        given().header("x-ms-lease-id", id).get(ACL).then().statusCode(200);

        given().header("x-ms-lease-id", otherId()).get(PROPS).then().statusCode(412)
                .header("x-ms-error-code", "LeaseIdMismatchWithContainerOperation");
        given().header("x-ms-lease-id", id).get(PROPS).then().statusCode(200);
    }

    @Test
    void aLeaseIdOnTheAclOfAnUnleasedContainerIsRefused() {
        given().header("x-ms-lease-id", otherId()).put(ACL).then().statusCode(412)
                .header("x-ms-error-code", "LeaseNotPresentWithContainerOperation");
        given().put(ACL).then().statusCode(200);
    }

    @Test
    void listContainersReportsEachContainersLease() {
        acquire(CONTAINER, "-1");
        given().put(ACCOUNT + "lease-fixed?restype=container").then().statusCode(201);
        acquire("lease-fixed", "30");
        given().put(ACCOUNT + "lease-free?restype=container").then().statusCode(201);

        given().get("/devstoreaccount1?comp=list").then().statusCode(200)
                .body(matchesPattern(propertiesOf(CONTAINER, "<LeaseStatus>locked</LeaseStatus>"
                        + "<LeaseState>leased</LeaseState><LeaseDuration>infinite</LeaseDuration>")))
                .body(matchesPattern(propertiesOf("lease-fixed", "<LeaseDuration>fixed</LeaseDuration>")))
                .body(matchesPattern(propertiesOf("lease-free",
                        "<LeaseStatus>unlocked</LeaseStatus><LeaseState>available</LeaseState>")))
                .body(not(matchesPattern(propertiesOf("lease-free", "<LeaseDuration"))));
    }

    @Test
    void leasingAMissingContainerIsNotFound() {
        lease("missing", "acquire", "x-ms-lease-duration", "-1").then().statusCode(404)
                .header("x-ms-error-code", "ContainerNotFound");
    }

    @Test
    void aRecreatedContainerHasNoLease() {
        String id = acquire(CONTAINER, "-1");
        given().header("x-ms-lease-id", id).delete(PROPS).then().statusCode(202);

        given().put(PROPS).then().statusCode(201);

        given().get(PROPS).then().statusCode(200)
                .header("x-ms-lease-status", "unlocked")
                .header("x-ms-lease-state", "available");
        given().delete(PROPS).then().statusCode(202);
    }

    @Test
    void aBlobLeaseDoesNotLeaseItsContainer() {
        given().header("x-ms-blob-type", "BlockBlob").body("data").put(BASE + "/file").then().statusCode(201);
        given().header("x-ms-lease-action", "acquire").header("x-ms-lease-duration", "-1")
                .put(BASE + "/file?comp=lease").then().statusCode(201);

        given().get(PROPS).then().statusCode(200)
                .header("x-ms-lease-state", "available");
        acquire(CONTAINER, "-1");
        given().get(BASE + "/file").then().statusCode(200)
                .header("x-ms-lease-state", "leased");
    }

    @Test
    void aContainerLeaseDoesNotLeaseItsBlobs() {
        String id = acquire(CONTAINER, "-1");

        given().header("x-ms-blob-type", "BlockBlob").body("data").put(BASE + "/file").then().statusCode(201);
        given().head(BASE + "/file").then().statusCode(200)
                .header("x-ms-lease-state", "available");
        given().delete(BASE + "/file").then().statusCode(202);

        lease(CONTAINER, "release", "x-ms-lease-id", id).then().statusCode(200);
    }

    /** Learn's Lease Container page: an account SAS for the Blob service at container level with Write leases one. */
    @Test
    void anAccountSasWithWriteAcquiresTheContainerLease() {
        Map<String, String> sas = StorageSigning.accountSas("b", "c", "w").query();

        sasLease(sas, "acquire", "x-ms-lease-duration", "-1").then().statusCode(201)
                .header("x-ms-lease-id", not(emptyOrNullString()));
        given().get(PROPS).then().statusCode(200).header("x-ms-lease-state", "leased");
    }

    @Test
    void anAccountSasWithoutWriteCannotAcquireTheContainerLease() {
        Map<String, String> sas = StorageSigning.accountSas("b", "c", "rdl").query();

        sasLease(sas, "acquire", "x-ms-lease-duration", "-1").then().statusCode(403)
                .header("x-ms-error-code", "AuthorizationPermissionMismatch");
        given().get(PROPS).then().statusCode(200).header("x-ms-lease-state", "available");
    }

    @Test
    void anAccountSasWithoutTheContainerResourceTypeCannotLeaseTheContainer() {
        Map<String, String> sas = StorageSigning.accountSas("b", "o", "w").query();

        sasLease(sas, "acquire", "x-ms-lease-duration", "-1").then().statusCode(403)
                .header("x-ms-error-code", "AuthorizationResourceTypeMismatch");
    }

    /** Learn's Lease Container page takes no service or user delegation SAS, whatever it grants; Azurite agrees. */
    @Test
    void aServiceSasCannotLeaseTheContainer() {
        Map<String, String> sas = containerSas("racwdl");

        sasLease(sas, "acquire", "x-ms-lease-duration", "-1").then().statusCode(403)
                .header("x-ms-error-code", "AuthorizationFailure");
        given().get(PROPS).then().statusCode(200).header("x-ms-lease-state", "available");
    }

    /** From version 2017-07-29 an account SAS with Delete breaks a lease too (Create an account SAS, footnote 1). */
    @Test
    void anAccountSasWithDeleteBreaksTheContainerLease() {
        acquire(CONTAINER, "-1");
        Map<String, String> sas = StorageSigning.accountSas("b", "c", "d").version("2017-07-29").query();

        sasLease(sas, "break", "x-ms-lease-break-period", "0").then().statusCode(202);
        given().get(PROPS).then().statusCode(200).header("x-ms-lease-state", "broken");
    }

    @Test
    void anAccountSasWithDeleteBeforeVersion20170729CannotBreakTheContainerLease() {
        acquire(CONTAINER, "-1");
        Map<String, String> sas = StorageSigning.accountSas("b", "c", "d").version("2016-05-31").query();

        sasLease(sas, "break", "x-ms-lease-break-period", "0").then().statusCode(403)
                .header("x-ms-error-code", "AuthorizationPermissionMismatch");
        given().get(PROPS).then().statusCode(200).header("x-ms-lease-state", "leased");
    }

    /**
     * The request's {@code x-ms-version}, not the SAS's {@code sv}, decides whether Delete breaks a lease: a live probe
     * against Azure on 2026-12-13 broke the lease with an {@code sv=2017-04-17} SAS at {@code x-ms-version 2025-11-05}.
     */
    @Test
    void anOldAccountSasWithDeleteBreaksTheContainerLeaseOnARequestOfANewerVersion() {
        acquire(CONTAINER, "-1");
        Map<String, String> sas = StorageSigning.accountSas("b", "c", "d").version("2017-04-17").query();

        sasLease(sas, "break", "x-ms-lease-break-period", "0", "x-ms-version", "2025-11-05").then().statusCode(202);
        given().get(PROPS).then().statusCode(200).header("x-ms-lease-state", "broken");
    }

    /** Probed on 2026-12-13: an {@code sv=2022-11-02} SAS with Delete was refused at x-ms-version 2017-04-17. */
    @Test
    void aNewAccountSasWithDeleteCannotBreakTheContainerLeaseOnARequestOfAnOlderVersion() {
        acquire(CONTAINER, "-1");
        Map<String, String> sas = StorageSigning.accountSas("b", "c", "d").version("2022-11-02").query();

        sasLease(sas, "break", "x-ms-lease-break-period", "0", "x-ms-version", "2017-04-17").then().statusCode(403)
                .header("x-ms-error-code", "AuthorizationPermissionMismatch");
        given().get(PROPS).then().statusCode(200).header("x-ms-lease-state", "leased");

        sasLease(sas, "break", "x-ms-lease-break-period", "0", "x-ms-version", "2017-07-29").then().statusCode(202);
    }

    @Test
    void anAccountSasWithDeleteCannotAcquireTheContainerLease() {
        Map<String, String> sas = StorageSigning.accountSas("b", "c", "d").query();

        sasLease(sas, "acquire", "x-ms-lease-duration", "-1").then().statusCode(403)
                .header("x-ms-error-code", "AuthorizationPermissionMismatch");
    }

    private static Response sasLease(Map<String, String> sas, String action, String... headers) {
        RequestSpecification spec = given().queryParams(sas).header("x-ms-lease-action", action);
        for (int i = 0; i < headers.length; i += 2) {
            spec = spec.header(headers[i], headers[i + 1]);
        }
        return spec.put(BASE + "?restype=container&comp=lease");
    }

    /** A container service SAS for {@link #CONTAINER}, signed the way the SDKs sign one. */
    private static Map<String, String> containerSas(String permissions) {
        String version = "2020-12-06";
        String expiry = StorageSigning.inSeconds(3600);
        String fields = String.join("\n",
                permissions,
                "",                                  // signed start time
                expiry,
                "/blob/" + StorageSigning.ACCOUNT + "/" + CONTAINER,
                "", "", "",                          // identifier, IP range, protocol
                version,
                "c",                                 // signed resource: the container
                "",                                  // snapshot time
                "",                                  // encryption scope
                "", "", "", "", "");                 // cache-control, disposition, encoding, language, content type
        Map<String, String> query = new LinkedHashMap<>();
        query.put("sv", version);
        query.put("sr", "c");
        query.put("sp", permissions);
        query.put("se", expiry);
        query.put("sig", StorageSigning.hmac(StorageSigning.DEV_KEY, fields));
        return query;
    }

    /** A List Containers pattern in which {@code name}'s properties contain {@code fragment}. */
    private static String propertiesOf(String name, String fragment) {
        return "(?s).*<Name>" + name + "</Name><Properties>(?:(?!</Properties>).)*" + fragment + ".*";
    }

    private static Response lease(String container, String action, String... headers) {
        RequestSpecification spec = given().header("x-ms-lease-action", action);
        for (int i = 0; i < headers.length; i += 2) {
            spec = spec.header(headers[i], headers[i + 1]);
        }
        return spec.put(ACCOUNT + container + "?restype=container&comp=lease");
    }

    private static Response deleteFilesystem() {
        return given().header("Host", "devstoreaccount1.dfs.core.windows.net")
                .delete("/" + CONTAINER + "?resource=filesystem");
    }

    private static String acquire(String container, String duration) {
        return lease(container, "acquire", "x-ms-lease-duration", duration).then().statusCode(201)
                .extract().header("x-ms-lease-id");
    }

    private static String otherId() {
        return UUID.randomUUID().toString();
    }
}
