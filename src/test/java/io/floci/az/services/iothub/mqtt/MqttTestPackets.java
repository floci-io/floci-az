package io.floci.az.services.iothub.mqtt;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/** MQTT packets as a client writes them, for the tests that speak to the front door byte by byte. */
public final class MqttTestPackets {

    private MqttTestPackets() {
    }

    /**
     * A CONNECT as an MQTT 3.1.1 client writes it, with a keep-alive of 60 s; a will, when given, carries
     * {@code bye}.
     */
    public static byte[] connect(int level, int flags, String clientId, String willTopic, String user,
                                  String password) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        string(body, "MQTT");
        body.write(level);
        body.write(flags);
        body.write(0);
        body.write(60);
        string(body, clientId);
        if (willTopic != null) {
            string(body, willTopic);
            string(body, "bye");
        }
        if (user != null) {
            string(body, user);
        }
        if (password != null) {
            string(body, password);
        }
        byte[] variable = body.toByteArray();
        ByteArrayOutputStream packet = new ByteArrayOutputStream();
        packet.write(0x10);
        int remaining = variable.length;
        do {
            int digit = remaining % 128;
            remaining /= 128;
            packet.write(remaining > 0 ? digit | 0x80 : digit);
        } while (remaining > 0);
        packet.writeBytes(variable);
        return packet.toByteArray();
    }

    private static void string(ByteArrayOutputStream out, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        out.write(bytes.length >> 8);
        out.write(bytes.length & 0xFF);
        out.writeBytes(bytes);
    }
}
