package io.floci.az.services.iothub.mqtt;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("IoT Hub: the property bag of a telemetry topic")
class IotHubPropertyBagTest {

    @Test
    void systemPropertiesLoseTheirPrefixAndEverythingIsDecoded() {
        IotHubPropertyBag bag = IotHubPropertyBag.parse("$.ct=application%2Fjson&$.ce=utf-8&room=lab%201&a+b=c");
        assertEquals(Map.of("ct", "application/json", "ce", "utf-8"), bag.system());
        assertEquals(Map.of("room", "lab 1", "a+b", "c"), bag.application());
    }

    @Test
    void anEmptyBagOrPairIsNothingAndAKeyWithoutValueIsEmpty() {
        assertEquals(new IotHubPropertyBag(Map.of(), Map.of()), IotHubPropertyBag.parse(""));
        assertEquals(new IotHubPropertyBag(Map.of(), Map.of()), IotHubPropertyBag.parse(null));
        assertEquals(Map.of("flag", ""), IotHubPropertyBag.parse("&flag&").application());
    }

    @Test
    void aMalformedEscapeIsKeptAsSent() {
        assertEquals(Map.of("k", "100%"), IotHubPropertyBag.parse("k=100%").application());
    }
}
