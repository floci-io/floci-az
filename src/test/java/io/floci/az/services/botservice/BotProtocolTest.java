package io.floci.az.services.botservice;

import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;

import static org.junit.jupiter.api.Assertions.assertThrows;

class BotProtocolTest {

    @Test
    void rejectsTrailingJsonTokens() {
        assertThrows(JacksonException.class, () -> BotProtocol.JSON.readTree("{} {}"));
    }
}
