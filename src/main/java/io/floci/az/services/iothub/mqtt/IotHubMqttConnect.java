package io.floci.az.services.iothub.mqtt;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * The MQTT 3.1.1 CONNECT packet as the front door reads it, and the CONNACK it refuses a connection with. The front
 * door reads only this first packet: every later one passes through to the hub's broker unread.
 *
 * @param protocolLevel 4 for MQTT 3.1.1
 * @param flags         the connect flags as sent
 * @param keepAlive     the keep-alive, in seconds
 * @param clientId      the client identifier; a device's must be its device ID
 * @param willTopic     the will topic, or null without a will
 * @param willMessage   the will message, or null without a will
 * @param username      the user name, or null
 * @param password      the password, or null; a device's is its SAS token
 */
public record IotHubMqttConnect(int protocolLevel, int flags, int keepAlive, String clientId, String willTopic,
                                byte[] willMessage, String username, byte[] password) {

    /** MQTT 3.1.1's protocol level. */
    public static final int MQTT_3_1_1 = 4;

    /** CONNACK return codes (MQTT 3.1.1, 3.2.2.3). */
    public static final int UNACCEPTABLE_PROTOCOL_VERSION = 1;
    public static final int IDENTIFIER_REJECTED = 2;
    public static final int SERVER_UNAVAILABLE = 3;
    public static final int BAD_USER_NAME_OR_PASSWORD = 4;
    public static final int NOT_AUTHORIZED = 5;

    private static final int CONNECT = 1;
    private static final int USER_NAME_FLAG = 0x80;
    private static final int PASSWORD_FLAG = 0x40;
    private static final int WILL_FLAG = 0x04;
    private static final int RESERVED_FLAG = 0x01;

    /** A first packet that is not a well-formed CONNECT: the connection is closed without an answer. */
    public static final class MalformedException extends Exception {
        MalformedException(String message) {
            super(message);
        }
    }

    /**
     * The length of the whole first packet once {@code bytes} holds its fixed header, or -1 while more is needed.
     *
     * @throws MalformedException when the packet is not a CONNECT or its remaining length is malformed
     */
    public static int packetLength(byte[] bytes, int available) throws MalformedException {
        if (available < 1) {
            return -1;
        }
        if ((bytes[0] & 0xFF) >> 4 != CONNECT || (bytes[0] & 0x0F) != 0) {
            throw new MalformedException("The first packet is not a CONNECT.");
        }
        int remaining = 0;
        int multiplier = 1;
        for (int i = 1; i <= 4; i++) {
            if (i >= available) {
                return -1;
            }
            int digit = bytes[i] & 0xFF;
            remaining += (digit & 0x7F) * multiplier;
            if ((digit & 0x80) == 0) {
                return i + 1 + remaining;
            }
            multiplier *= 128;
        }
        throw new MalformedException("The remaining length is malformed.");
    }

    /**
     * Reads a whole CONNECT packet. A protocol level other than 4 is read too, as far as its level, so the caller can
     * answer it with {@link #UNACCEPTABLE_PROTOCOL_VERSION}; its other fields are then null.
     */
    public static IotHubMqttConnect parse(byte[] packet) throws MalformedException {
        Reader in = new Reader(packet);
        in.skipFixedHeader();
        String protocolName = in.string();
        int level = in.u8();
        if (!"MQTT".equals(protocolName) || level != MQTT_3_1_1) {
            if (!"MQTT".equals(protocolName) && !"MQIsdp".equals(protocolName)) {
                throw new MalformedException("The protocol name is not MQTT.");
            }
            return new IotHubMqttConnect(level, 0, 0, null, null, null, null, null);
        }
        int flags = in.u8();
        if ((flags & RESERVED_FLAG) != 0) {
            throw new MalformedException("The reserved connect flag is set.");
        }
        int keepAlive = in.u16();
        String clientId = in.string();
        String willTopic = null;
        byte[] willMessage = null;
        if ((flags & WILL_FLAG) != 0) {
            willTopic = in.string();
            willMessage = in.binary();
        }
        String username = (flags & USER_NAME_FLAG) != 0 ? in.string() : null;
        byte[] password = (flags & PASSWORD_FLAG) != 0 ? in.binary() : null;
        if (!in.atEnd()) {
            throw new MalformedException("The CONNECT packet is longer than its fields.");
        }
        return new IotHubMqttConnect(level, flags, keepAlive, clientId, willTopic, willMessage, username, password);
    }

    /** The password as text: a device's SAS token. */
    public String passwordText() {
        return password == null ? null : new String(password, StandardCharsets.UTF_8);
    }

    /**
     * This CONNECT as the front door forwards it to the hub's broker: without the password, which it has checked
     * and keeps from the sidecar, and with the user name {@code {secret}:{generationId}:{user name}}: the secret
     * proves to the broker's plugin that the connection came through floci-az, and the generation of the device
     * floci-az authenticated goes with each message the connection publishes.
     */
    public byte[] forBroker(String secret, String generationId) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeString(body, "MQTT");
        body.write(protocolLevel);
        body.write(flags & ~PASSWORD_FLAG);
        body.write(keepAlive >> 8);
        body.write(keepAlive & 0xFF);
        writeString(body, clientId);
        if (willTopic != null) {
            writeString(body, willTopic);
            writeBinary(body, willMessage);
        }
        if (username != null) {
            writeString(body, secret + ":" + generationId + ":" + username);
        }
        byte[] variable = body.toByteArray();
        ByteArrayOutputStream packet = new ByteArrayOutputStream();
        packet.write(CONNECT << 4);
        int remaining = variable.length;
        do {
            int digit = remaining % 128;
            remaining /= 128;
            packet.write(remaining > 0 ? digit | 0x80 : digit);
        } while (remaining > 0);
        packet.writeBytes(variable);
        return packet.toByteArray();
    }

    /** A CONNACK with {@code returnCode}, without a session present. */
    public static byte[] connack(int returnCode) {
        return new byte[]{0x20, 0x02, 0x00, (byte) returnCode};
    }

    private static void writeString(ByteArrayOutputStream out, String text) {
        writeBinary(out, text.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeBinary(ByteArrayOutputStream out, byte[] bytes) {
        if (bytes.length > 0xFFFF) {
            throw new IllegalArgumentException("An MQTT string holds at most 65535 bytes");
        }
        out.write(bytes.length >> 8);
        out.write(bytes.length & 0xFF);
        out.writeBytes(bytes);
    }

    private static final class Reader {
        private final byte[] bytes;
        private int position;

        Reader(byte[] bytes) {
            this.bytes = bytes;
        }

        void skipFixedHeader() throws MalformedException {
            position = 1;
            while (position < bytes.length && (bytes[position] & 0x80) != 0) {
                position++;
            }
            position++;
            if (position > bytes.length) {
                throw new MalformedException("The CONNECT packet is truncated.");
            }
        }

        int u8() throws MalformedException {
            need(1);
            return bytes[position++] & 0xFF;
        }

        int u16() throws MalformedException {
            need(2);
            int value = ((bytes[position] & 0xFF) << 8) | (bytes[position + 1] & 0xFF);
            position += 2;
            return value;
        }

        byte[] binary() throws MalformedException {
            int length = u16();
            need(length);
            byte[] value = new byte[length];
            System.arraycopy(bytes, position, value, 0, length);
            position += length;
            return value;
        }

        /**
         * An MQTT UTF-8 string. Ill-formed UTF-8 and U+0000 make the packet malformed (MQTT 3.1.1, 1.5.3): the
         * connection is closed rather than the text passed on with replacement characters.
         */
        String string() throws MalformedException {
            String text;
            try {
                text = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(binary()))
                        .toString();
            } catch (CharacterCodingException e) {
                throw new MalformedException("A string of the CONNECT packet is not well-formed UTF-8.");
            }
            if (text.indexOf('\u0000') >= 0) {
                throw new MalformedException("A string of the CONNECT packet holds U+0000.");
            }
            return text;
        }

        boolean atEnd() {
            return position == bytes.length;
        }

        private void need(int count) throws MalformedException {
            if (position + count > bytes.length) {
                throw new MalformedException("The CONNECT packet is truncated.");
            }
        }
    }
}
