package io.floci.az.services.vm;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.equalTo;

/** {@code floci-az.services.vm.enabled=false} stops the ARM lane serving the VM types, extensions included. */
@QuarkusTest
@TestProfile(VmDisabledTest.DisabledProfile.class)
class VmDisabledTest {

    public static class DisabledProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-az.services.vm.enabled", "false");
        }
    }

    private static final String VM = "/subscriptions/sub-vmoff/resourceGroups/rg-vmoff/providers/Microsoft.Compute/"
        + "virtualMachines/off";

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "/extensions/script"})
    void aPutOfAVmTypeAnswersNotFound(String child) {
        given().contentType(ContentType.JSON).body("{\"location\":\"eastus\",\"properties\":{}}")
            .when().put(VM + child + "?api-version=2024-03-01")
            .then().statusCode(404)
            .body("error.code", equalTo("ResourceNotFound"));
    }

    @Test
    void aPutOfASqlVirtualMachineAnswersNotFound() {
        given().contentType(ContentType.JSON).body("{\"location\":\"eastus\",\"properties\":{}}")
            .when().put("/subscriptions/sub-vmoff/resourceGroups/rg-vmoff/providers/Microsoft.SqlVirtualMachine/"
                + "sqlVirtualMachines/off?api-version=2023-10-01")
            .then().statusCode(404)
            .body("error.code", equalTo("ResourceNotFound"));
    }

    @Test
    void theRestOfTheArmPlaneKeepsWorking() {
        given().contentType(ContentType.JSON).body("{\"location\":\"eastus\"}")
            .when().put("/subscriptions/sub-vmoff/resourceGroups/rg-vmoff?api-version=2021-04-01")
            .then().statusCode(anyOf(equalTo(200), equalTo(201)));
    }
}
