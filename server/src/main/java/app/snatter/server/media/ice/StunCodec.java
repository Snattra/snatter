package app.snatter.server.media.ice;

import app.snatter.server.media.ice.StunAttribute.ErrorCode;
import app.snatter.server.media.ice.StunAttribute.IceControlled;
import app.snatter.server.media.ice.StunAttribute.IceControlling;
import app.snatter.server.media.ice.StunAttribute.Priority;
import app.snatter.server.media.ice.StunAttribute.UnknownAttributes;
import app.snatter.server.media.ice.StunAttribute.UseCandidate;
import app.snatter.server.media.ice.StunAttribute.Username;
import app.snatter.server.media.ice.StunAttribute.XorMappedAddress;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.zip.CRC32;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** The bytes of STUN messages (RFC 8489 §5 and §14, RFC 8445 §16.1). */
final class StunCodec {

    static final int MAGIC_COOKIE = 0x2112A442;
    private static final int HEADER = 20;

    private static final int XOR_MAPPED_ADDRESS = 0x0020;
    private static final int USERNAME = 0x0006;
    private static final int MESSAGE_INTEGRITY = 0x0008;
    private static final int ERROR_CODE = 0x0009;
    private static final int UNKNOWN_ATTRIBUTES = 0x000A;
    private static final int PRIORITY = 0x0024;
    private static final int USE_CANDIDATE = 0x0025;
    private static final int FINGERPRINT = 0x8028;
    private static final int ICE_CONTROLLED = 0x8029;
    private static final int ICE_CONTROLLING = 0x802A;

    private static final int INTEGRITY_LENGTH = 20;
    private static final int FINGERPRINT_XOR = 0x5354554E;
    private static final int IPV4 = 0x01;
    private static final int IPV6 = 0x02;

    private StunCodec() {
    }

    // Encoding

    private record Field(int type, byte[] value) {

        int size() {
            return 4 + padded(value.length);
        }
    }

    static byte[] encode(StunMessage message, String password) {
        List<Field> fields = message.attributes().stream().map(a -> field(a, message.transactionId())).toList();
        int size = HEADER + fields.stream().mapToInt(Field::size).sum()
            + (password == null ? 0 : 4 + INTEGRITY_LENGTH) + 4 + 4;
        if (size - HEADER > 0xFFFF) {
            throw new IllegalArgumentException("Longer than a STUN message can say: " + size + " bytes");
        }
        ByteBuffer out = ByteBuffer.allocate(size);
        out.putShort((short) message.type().code).putShort((short) 0).putInt(MAGIC_COOKIE)
            .putLong(message.transactionId().high()).putInt(message.transactionId().low());
        for (Field f : fields) {
            out.putShort((short) f.type()).putShort((short) f.value().length).put(f.value());
            out.position(out.position() + padded(f.value().length) - f.value().length);
        }
        byte[] bytes = out.array();
        if (password != null) {
            // The length counts MESSAGE-INTEGRITY, and not the FINGERPRINT after it (RFC 8489 §14.5).
            out.putShort(2, (short) (out.position() + 4 + INTEGRITY_LENGTH - HEADER));
            byte[] hmac = hmac(password, bytes, out.position());
            out.putShort((short) MESSAGE_INTEGRITY).putShort((short) INTEGRITY_LENGTH).put(hmac);
        }
        out.putShort(2, (short) (size - HEADER));
        int crc = fingerprint(bytes, 0, out.position());
        out.putShort((short) FINGERPRINT).putShort((short) 4).putInt(crc);
        return bytes;
    }

    private static Field field(StunAttribute attribute, TransactionId id) {
        return switch (attribute) {
            case Username u -> new Field(USERNAME, u.value().getBytes(StandardCharsets.UTF_8));
            case Priority p -> new Field(PRIORITY, ByteBuffer.allocate(4).putInt((int) p.value()).array());
            case UseCandidate _ -> new Field(USE_CANDIDATE, new byte[0]);
            case IceControlled c -> new Field(ICE_CONTROLLED, ByteBuffer.allocate(8).putLong(c.tieBreaker()).array());
            case IceControlling c -> new Field(ICE_CONTROLLING, ByteBuffer.allocate(8).putLong(c.tieBreaker()).array());
            case XorMappedAddress x -> new Field(XOR_MAPPED_ADDRESS, xorAddress(x.address(), id));
            case ErrorCode e -> {
                byte[] reason = e.reason().getBytes(StandardCharsets.UTF_8);
                yield new Field(ERROR_CODE, ByteBuffer.allocate(4 + reason.length)
                    .putShort((short) 0).put((byte) (e.code() / 100)).put((byte) (e.code() % 100)).put(reason)
                    .array());
            }
            case UnknownAttributes u -> {
                ByteBuffer types = ByteBuffer.allocate(2 * u.types().size());
                u.types().forEach(t -> types.putShort((short) (int) t));
                yield new Field(UNKNOWN_ATTRIBUTES, types.array());
            }
        };
    }

    /** The family, the port and the address, each XOR'd with the cookie and, for IPv6, the transaction id. */
    private static byte[] xorAddress(InetSocketAddress address, TransactionId id) {
        byte[] ip = address.getAddress().getAddress();
        xor(ip, id);
        return ByteBuffer.allocate(4 + ip.length)
            .put((byte) 0).put((byte) (ip.length == 4 ? IPV4 : IPV6))
            .putShort((short) (address.getPort() ^ MAGIC_COOKIE >>> 16))
            .put(ip)
            .array();
    }

    private static void xor(byte[] ip, TransactionId id) {
        byte[] mask = ByteBuffer.allocate(16).putInt(MAGIC_COOKIE).putLong(id.high()).putInt(id.low()).array();
        for (int i = 0; i < ip.length; i++) {
            ip[i] ^= mask[i];
        }
    }

    // Decoding

    static Optional<StunMessage.Received> decode(byte[] datagram, int offset, int length) {
        if (offset < 0 || length < HEADER || offset > datagram.length - length) {
            return Optional.empty();
        }
        ByteBuffer in = ByteBuffer.wrap(datagram, offset, length).slice();
        int typeCode = in.getShort(0) & 0xffff;
        int bodyLength = in.getShort(2) & 0xffff;
        if ((typeCode & 0xC000) != 0 || bodyLength % 4 != 0 || HEADER + bodyLength != length
            || in.getInt(4) != MAGIC_COOKIE) {
            return Optional.empty();
        }
        Optional<StunMessage.Type> type = StunMessage.Type.of(typeCode);
        if (type.isEmpty()) {
            return Optional.empty();
        }
        TransactionId id = new TransactionId(in.getLong(8), in.getInt(16));

        List<StunAttribute> attributes = new ArrayList<>();
        List<Integer> unknownRequired = new ArrayList<>();
        int integrityAt = -1;
        int fingerprintAt = -1;
        for (int at = HEADER; at < length; ) {
            if (fingerprintAt >= 0) {
                return Optional.empty();
            }
            int attributeType = in.getShort(at) & 0xffff;
            int valueLength = in.getShort(at + 2) & 0xffff;
            int next = at + 4 + padded(valueLength);
            if (next > length) {
                return Optional.empty();
            }
            if (attributeType == FINGERPRINT) {
                if (valueLength != 4) {
                    return Optional.empty();
                }
                fingerprintAt = at;
            } else if (integrityAt >= 0) {
                // Only FINGERPRINT counts after MESSAGE-INTEGRITY (RFC 8489 §14.5).
            } else if (attributeType == MESSAGE_INTEGRITY) {
                if (valueLength != INTEGRITY_LENGTH) {
                    return Optional.empty();
                }
                integrityAt = at;
            } else {
                ByteBuffer value = in.slice(at + 4, valueLength);
                Optional<StunAttribute> read;
                try {
                    read = attribute(attributeType, value, id);
                } catch (MalformedAttribute e) {
                    return Optional.empty();
                }
                read.ifPresentOrElse(attributes::add, () -> {
                    if (attributeType < 0x8000) {
                        unknownRequired.add(attributeType);
                    }
                });
            }
            at = next;
        }
        if (fingerprintAt >= 0 && in.getInt(fingerprintAt + 4) != fingerprint(datagram, offset, fingerprintAt)) {
            return Optional.empty();
        }
        byte[] bytes = Arrays.copyOfRange(datagram, offset, offset + length);
        return Optional.of(new StunMessage.Received(new StunMessage(type.get(), id, attributes), bytes, integrityAt,
            fingerprintAt >= 0, unknownRequired));
    }

    private static final class MalformedAttribute extends Exception {

        MalformedAttribute() {
            super(null, null, false, false);
        }
    }

    /** The attribute, or empty for a type this code does not read. */
    private static Optional<StunAttribute> attribute(int type, ByteBuffer value, TransactionId id)
        throws MalformedAttribute {
        int length = value.remaining();
        return Optional.ofNullable(switch (type) {
            case USERNAME -> new Username(utf8(value));
            case PRIORITY -> new Priority(Integer.toUnsignedLong(exactly(4, value).getInt(0)));
            case USE_CANDIDATE -> {
                exactly(0, value);
                yield new UseCandidate();
            }
            case ICE_CONTROLLED -> new IceControlled(exactly(8, value).getLong(0));
            case ICE_CONTROLLING -> new IceControlling(exactly(8, value).getLong(0));
            case XOR_MAPPED_ADDRESS -> {
                int family = length >= 2 ? value.get(1) : -1;
                if (!(family == IPV4 && length == 8 || family == IPV6 && length == 20)) {
                    throw new MalformedAttribute();
                }
                byte[] ip = new byte[length - 4];
                value.get(4, ip);
                xor(ip, id);
                int port = (value.getShort(2) & 0xffff) ^ MAGIC_COOKIE >>> 16;
                yield new XorMappedAddress(new InetSocketAddress(address(ip), port));
            }
            case ERROR_CODE -> {
                if (length < 4) {
                    throw new MalformedAttribute();
                }
                int errorClass = value.get(2) & 0x07;
                int number = value.get(3) & 0xff;
                if (errorClass < 3 || errorClass > 6 || number > 99) {
                    throw new MalformedAttribute();
                }
                yield new ErrorCode(errorClass * 100 + number, utf8(value.slice(4, length - 4)));
            }
            case UNKNOWN_ATTRIBUTES -> {
                if (length % 2 != 0) {
                    throw new MalformedAttribute();
                }
                List<Integer> types = new ArrayList<>();
                for (int i = 0; i < length; i += 2) {
                    types.add(value.getShort(i) & 0xffff);
                }
                yield new UnknownAttributes(types);
            }
            default -> null;
        });
    }

    private static ByteBuffer exactly(int length, ByteBuffer value) throws MalformedAttribute {
        if (value.remaining() != length) {
            throw new MalformedAttribute();
        }
        return value;
    }

    /** Text that is not UTF-8 is malformed, not read with replacement characters. */
    private static String utf8(ByteBuffer value) throws MalformedAttribute {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(value.duplicate()).toString();
        } catch (CharacterCodingException e) {
            throw new MalformedAttribute();
        }
    }

    private static InetAddress address(byte[] ip) {
        try {
            return InetAddress.getByAddress(ip);
        } catch (UnknownHostException e) {
            throw new IllegalStateException("4 or 16 bytes are an address", e);
        }
    }

    // MESSAGE-INTEGRITY and FINGERPRINT

    /**
     * Whether the MESSAGE-INTEGRITY at {@code at} is the HMAC of what comes
     * before it, with the length as if the message ended right after it.
     */
    static boolean integrityValid(byte[] message, int at, String password) {
        byte[] signed = Arrays.copyOf(message, at);
        ByteBuffer.wrap(signed).putShort(2, (short) (at + 4 + INTEGRITY_LENGTH - HEADER));
        byte[] expected = hmac(password, signed, at);
        return MessageDigest.isEqual(expected, Arrays.copyOfRange(message, at + 4, at + 4 + INTEGRITY_LENGTH));
    }

    private static byte[] hmac(String password, byte[] message, int length) {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(password.getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
            mac.update(message, 0, length);
            return mac.doFinal();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Every JDK has HMAC-SHA1", e);
        }
    }

    /** The CRC-32 of what comes before FINGERPRINT, XOR'd so that it differs from other protocols' (RFC 8489 §14.7). */
    private static int fingerprint(byte[] message, int offset, int length) {
        CRC32 crc = new CRC32();
        crc.update(message, offset, length);
        return (int) crc.getValue() ^ FINGERPRINT_XOR;
    }

    private static int padded(int length) {
        return (length + 3) & ~3;
    }
}
