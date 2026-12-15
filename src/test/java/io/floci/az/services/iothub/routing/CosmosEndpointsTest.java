package io.floci.az.services.iothub.routing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CosmosEndpointsTest {

    private static final Optional<String> PUBLIC = Optional.of("documents.azure.com");

    @ParameterizedTest
    @CsvSource({
            "https://telemetry.documents.azure.com:443/, telemetry",
            "https://telemetry.documents.azure.com/, telemetry",
            "https://telemetry.documents.azure.com, telemetry",
            "https://Telemetry.Documents.Azure.com:443/, telemetry",
            "http://localhost:4577/telemetry-cosmos/, telemetry",
            "https://floci-az:4577/telemetry-cosmos, telemetry",
            "http://127.0.0.1:4577/Telemetry-cosmos/, telemetry",
            "http://localhost:4577/my-acct-cosmos/, my-acct",
            "http://localhost:4577/-acct--cosmos/, -acct-"})
    void aLocalAccountIsNamedByAzuresFormOrFlociAzsOwn(String uri, String account) {
        assertEquals(Optional.of(account), CosmosEndpoints.account(uri, PUBLIC));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://telemetry.documents.azure.com/",
            "https://telemetry.documents.azure.com:8081/",
            "https://telemetry.documents.azure.us/",
            "https://a.b.documents.azure.com/",
            "https://telemetry.documents.azure.com/dbs/x",
            "https://telemetry.documents.azure.com/?x=1",
            "https://documents.azure.com/",
            "http://localhost:4577/telemetry/",
            "http://localhost:4577/dbs/telemetry-cosmos/",
            "http://localhost:4577/-cosmos/",
            "http://localhost:4577/--cosmos/",
            "https://-acct.documents.azure.com/",
            "ftp://localhost/telemetry-cosmos/",
            "not a url"})
    void anythingElseNamesNoAccount(String uri) {
        assertEquals(Optional.empty(), CosmosEndpoints.account(uri, PUBLIC));
    }

    @Test
    void azuresFormUsesTheHubsCloud() {
        assertEquals(Optional.of("gov"), CosmosEndpoints.account("https://gov.documents.azure.us/",
                Optional.of("documents.azure.us")));
        assertEquals(Optional.empty(), CosmosEndpoints.account("https://gov.documents.azure.us/", Optional.empty()));
        assertEquals(Optional.of("gov"), CosmosEndpoints.account("http://localhost:4577/gov-cosmos/",
                Optional.empty()), "floci-az's form needs no suffix");
    }

    @Test
    void theFlociFormIsRecognisedAlone() {
        assertTrue(CosmosEndpoints.isFlociForm("http://localhost:4577/acct-cosmos/"));
        assertFalse(CosmosEndpoints.isFlociForm("https://acct.documents.azure.com/"));
    }
}
