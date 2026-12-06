package io.floci.az.services.search;

import io.floci.az.services.search.SearchDocuments.Refused;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The secrets of custom Web API vectorizers: redacted on reads, kept by placeholders on updates. */
@DisplayName("Azure AI Search: custom vectorizer secrets")
class SearchVectorizerSecretsTest {

    private static Map<String, Object> definition(String uri, Map<String, Object> headers) {
        return Map.of("name", "i", "vectorSearch", Map.of("vectorizers", List.of(
                Map.of("name", "z", "kind", "customWebApi", "customWebApiParameters",
                        Map.of("uri", uri, "httpHeaders", headers)),
                Map.of("name", "o", "kind", "azureOpenAI", "azureOpenAIParameters", Map.of("deploymentId", "d")))));
    }

    private static Map<?, ?> parameters(Map<String, Object> definition) {
        return (Map<?, ?>) ((Map<?, ?>) ((List<?>) ((Map<?, ?>) definition.get("vectorSearch")).get("vectorizers"))
                .getFirst()).get("customWebApiParameters");
    }

    @Test
    void anIndexReadAnswersTheSensitiveQueryValuesAndEveryHeaderAsRedacted() {
        Map<String, Object> stored = definition("https://fn.example/api/embed?code=secret&mode=fast&sig=s#top",
                Map.of("api-key", "k"));
        Map<?, ?> shown = parameters(SearchVectorizerSecrets.redacted(stored));
        assertThat(shown.get("uri"),
                equalTo("https://fn.example/api/embed?code=<redacted>&mode=fast&sig=<redacted>#top"));
        assertThat(shown.get("httpHeaders"), equalTo(Map.of("api-key", "<redacted>")));
        // The stored definition is left as it is, and one without custom vectorizers is answered as it is.
        assertThat(parameters(stored).get("uri"),
                equalTo("https://fn.example/api/embed?code=secret&mode=fast&sig=s#top"));
        Map<String, Object> plain = Map.of("name", "p");
        assertThat(SearchVectorizerSecrets.redacted(plain), equalTo(plain));
    }

    @Test
    void anUpdateKeepsTheStoredSecretsForTheSameVectorizerAndEndpointOnly() {
        Map<String, Object> stored = definition("https://fn.example/api/embed?code=secret&mode=fast",
                Map.of("api-key", "k", "x-other", "o"));
        Map<?, ?> kept = parameters(SearchVectorizerSecrets.resolved(definition(
                "https://fn.example/api/embed?code=<redacted>&mode=slow",
                Map.of("api-key", "<unchanged>", "x-other", "new")), stored));
        assertThat(kept.get("uri"), equalTo("https://fn.example/api/embed?code=secret&mode=slow"));
        assertThat(kept.get("httpHeaders"), equalTo(Map.of("api-key", "k", "x-other", "new")));
        assertThat(parameters(SearchVectorizerSecrets.resolved(definition("<unchanged>", Map.of("api-key",
                "<redacted>")), stored)).get("uri"), equalTo("https://fn.example/api/embed?code=secret&mode=fast"));

        for (Map<String, Object> refused : List.of(
                // Another endpoint does not reuse the stored secrets.
                definition("https://other.example/api/embed?code=<redacted>", Map.of()),
                definition("https://other.example/api/embed", Map.of("api-key", "<redacted>")),
                definition("https://fn.example/api/embed?sig=<redacted>", Map.of()))) {
            Refused refusal = assertThrows(Refused.class, () -> SearchVectorizerSecrets.resolved(refused, stored));
            assertThat(refusal.response().getStatus(), equalTo(400));
            assertThat(String.valueOf(refusal.response().getEntity()), containsString("Send the actual secret value"));
        }
        // A placeholder cannot create a vectorizer.
        assertThrows(Refused.class, () -> SearchVectorizerSecrets.resolved(definition("<unchanged>", Map.of()),
                null));
    }
}
