package io.floci.az.services.graph;

import io.floci.az.services.entra.GraphDirectoryStore;
import io.floci.core.json.CoreJackson;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GraphUsersSelectTest {

    /** The context URL is built from the list and the body from the user, so a property added to one needs the other. */
    @Test
    void theSelectablePropertiesAreTheOnesAUserAnswers() {
        GraphUsers users = new GraphUsers(null, CoreJackson.jsonMapper(), null, "tenant", "");
        Set<String> expected = new HashSet<>(users.selectable(
                GraphDirectoryStore.user("tenant", "u1", "ana@example.test", "Ana", null)).keySet());
        expected.add("*");
        assertEquals(expected, GraphUsers.SELECTABLE);
    }
}
