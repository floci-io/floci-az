package io.floci.az.core.auth;

import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

class StorageAccessRefusalTest {

    @Test
    void authorizationFailureIsA403() {
        StorageAccessRefusal refusal = StorageAccessRefusal.authorizationFailure();

        assertEquals(403, refusal.status());
        assertEquals("AuthorizationFailure", refusal.code());
        assertEquals("This request is not authorized to perform this operation.", refusal.message());
    }

    @Test
    void noAuthenticationInformationIsA401() {
        StorageAccessRefusal refusal = StorageAccessRefusal.noAuthenticationInformation();

        assertEquals(401, refusal.status());
        assertEquals("NoAuthenticationInformation", refusal.code());
        assertEquals("Server failed to authenticate the request. Please refer to the information in the "
                + "www-authenticate header.", refusal.message());
        assertEquals(Optional.empty(), refusal.detail());
    }

    @Test
    void permissionMismatchNamesThePermission() {
        StorageAccessRefusal refusal = StorageAccessRefusal.permissionMismatch();

        assertEquals(403, refusal.status());
        assertEquals("AuthorizationPermissionMismatch", refusal.code());
        assertEquals("This request is not authorized to perform this operation using this permission.",
                refusal.message());
    }

    @Test
    void invalidAuthenticationInfoIsA401WithTheGivenMessage() {
        StorageAccessRefusal refusal = StorageAccessRefusal.invalidAuthenticationInfo("token expired");

        assertEquals(401, refusal.status());
        assertEquals("InvalidAuthenticationInfo", refusal.code());
        assertEquals("token expired", refusal.message());
    }

    @Test
    void authenticationFailedAsXmlCarriesItsDetail() {
        try (Response response = StorageAccessRefusal.authenticationFailed(Optional.of("bad signature")).toXml()) {
            assertEquals(403, response.getStatus());
            assertEquals("AuthenticationFailed", response.getHeaderString("x-ms-error-code"));
            assertThat(response.getEntity().toString(),
                    containsString("<AuthenticationErrorDetail>bad signature</AuthenticationErrorDetail>"));
        }
        try (Response response = StorageAccessRefusal.authenticationFailed(Optional.empty()).toXml()) {
            assertThat(response.getEntity().toString(), not(containsString("AuthenticationErrorDetail")));
        }
    }

    @Test
    void otherRefusalsAsXmlKeepTheirStatusAndCode() {
        try (Response response = StorageAccessRefusal.mismatch("AuthorizationServiceMismatch", "service").toXml()) {
            assertEquals(403, response.getStatus());
            assertEquals("AuthorizationServiceMismatch", response.getHeaderString("x-ms-error-code"));
            assertThat(response.getEntity().toString(), containsString("using this service."));
        }
        try (Response response = StorageAccessRefusal.invalidAuthenticationInfo("nope").toXml()) {
            assertEquals(401, response.getStatus());
        }
    }

    @Test
    void refusalsAsODataKeepTheirStatusAndCode() {
        try (Response response = StorageAccessRefusal.authenticationFailed(Optional.of("detail")).toOData()) {
            assertEquals(403, response.getStatus());
            assertEquals("AuthenticationFailed", response.getHeaderString("x-ms-error-code"));
        }
        try (Response response = StorageAccessRefusal.authorizationFailure().toOData()) {
            assertEquals(403, response.getStatus());
            assertEquals("AuthorizationFailure", response.getHeaderString("x-ms-error-code"));
        }
    }
}
