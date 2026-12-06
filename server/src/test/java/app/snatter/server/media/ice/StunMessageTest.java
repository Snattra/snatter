package app.snatter.server.media.ice;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.snatter.server.media.ice.StunAttribute.ErrorCode;
import app.snatter.server.media.ice.StunAttribute.IceControlled;
import app.snatter.server.media.ice.StunAttribute.IceControlling;
import app.snatter.server.media.ice.StunAttribute.Priority;
import app.snatter.server.media.ice.StunAttribute.UnknownAttributes;
import app.snatter.server.media.ice.StunAttribute.UseCandidate;
import app.snatter.server.media.ice.StunAttribute.Username;
import app.snatter.server.media.ice.StunAttribute.XorMappedAddress;
import app.snatter.server.media.ice.StunMessage.Received;
import app.snatter.server.media.ice.StunMessage.Type;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.stream.IntStream;
import org.ice4j.attribute.Attribute;
import org.ice4j.attribute.ErrorCodeAttribute;
import org.ice4j.attribute.UnknownAttributesAttribute;
import org.ice4j.attribute.XorMappedAddressAttribute;
import org.ice4j.message.Message;
import org.junit.jupiter.api.Test;

class StunMessageTest {

    // The ICE test vectors of RFC 5769 §2.1 to §2.3, as published.
    private static final byte[] SAMPLE_REQUEST = HexFormat.of().parseHex(
        "000100582112a442b7e7a701bc34d686fa87dfae802200105354554e20746573"
            + "7420636c69656e74002400046e0001ff80290008932ff9b151263b3600060009"
            + "6576746a3a68367659202020000800149aeaa70cbfd8cb56781ef2b5b2d3f249"
            + "c1b571a280280004e57a3bcf");
    private static final byte[] SAMPLE_IPV4_RESPONSE = HexFormat.of().parseHex(
        "0101003c2112a442b7e7a701bc34d686fa87dfae8022000b7465737420766563"
            + "746f7220002000080001a147e112a643000800142b91f599fd9e90c38c7489f9"
            + "2af9ba53f06be7d780280004c07d4c96");
    private static final byte[] SAMPLE_IPV6_RESPONSE = HexFormat.of().parseHex(
        "010100482112a442b7e7a701bc34d686fa87dfae8022000b7465737420766563"
            + "746f7220002000140002a1470113a9faa5d3f179bc25f4b5bed2b9d900080014"
            + "a382954e4be67bf11784c97c8292c275bfe3ed4180280004c8fb0b4c");
    private static final String PASSWORD = "VOkJxbRl1RmTxUk/WvJxBt";
    private static final TransactionId SAMPLE_ID = new TransactionId(0xb7e7a701bc34d686L, 0xfa87dfae);
    private static final InetSocketAddress SAMPLE_IPV4 = new InetSocketAddress("192.0.2.1", 32853);
    private static final InetSocketAddress SAMPLE_IPV6 =
        new InetSocketAddress("2001:db8:1234:5678:11:2233:4455:6677", 32853);

    @Test
    void readsTheSampleRequest() {
        Received received = read(SAMPLE_REQUEST);
        assertEquals(new StunMessage(Type.BINDING_REQUEST, SAMPLE_ID, List.of(
            new Priority(0x6e0001ffL), new IceControlled(0x932ff9b151263b36L), new Username("evtj:h6vY"))),
            received.message());
        assertTrue(received.fingerprinted());
        assertTrue(received.signedWith(PASSWORD));
        assertFalse(received.signedWith("VOkJxbRl1RmTxUk/WvJxBu"));
        // SOFTWARE is not read, and need not be understood.
        assertEquals(List.of(), received.unknownRequired());
    }

    @Test
    void readsTheSampleResponses() {
        for (var sample : List.of(new Sample(SAMPLE_IPV4_RESPONSE, SAMPLE_IPV4),
            new Sample(SAMPLE_IPV6_RESPONSE, SAMPLE_IPV6))) {
            Received received = read(sample.bytes());
            assertEquals(new StunMessage(Type.BINDING_SUCCESS, SAMPLE_ID, List.of(new XorMappedAddress(sample.address()))),
                received.message());
            assertTrue(received.fingerprinted());
            assertTrue(received.signedWith(PASSWORD));
        }
    }

    private record Sample(byte[] bytes, InetSocketAddress address) {
    }

    @Test
    void aChangedByteNeverLeavesAMessageBothFingerprintedAndSigned() {
        for (int i = 0; i < SAMPLE_REQUEST.length; i++) {
            Optional<Received> read = readChanged(SAMPLE_REQUEST, i);
            assertFalse(read.isPresent() && read.get().fingerprinted() && read.get().signedWith(PASSWORD), "byte " + i);
        }

        // Without its FINGERPRINT, the request is still signed, and only the signature protects it.
        byte[] unfingerprinted = Arrays.copyOf(SAMPLE_REQUEST, SAMPLE_REQUEST.length - 8);
        unfingerprinted[3] -= 8;
        assertTrue(read(unfingerprinted).signedWith(PASSWORD));
        assertFalse(read(unfingerprinted).fingerprinted());
        for (int i = 0; i < unfingerprinted.length; i++) {
            Optional<Received> read = readChanged(unfingerprinted, i);
            assertFalse(read.isPresent() && read.get().signedWith(PASSWORD), "byte " + i);
        }
    }

    private static Optional<Received> readChanged(byte[] message, int at) {
        byte[] changed = message.clone();
        changed[at] ^= 0x01;
        return StunMessage.decode(changed, 0, changed.length);
    }

    @Test
    void writesTheSampleAddressesAsTheSamplesDo() {
        // In the samples, XOR-MAPPED-ADDRESS follows the header and 16 bytes of SOFTWARE.
        for (var sample : List.of(new Sample(SAMPLE_IPV4_RESPONSE, SAMPLE_IPV4),
            new Sample(SAMPLE_IPV6_RESPONSE, SAMPLE_IPV6))) {
            byte[] written = new StunMessage(Type.BINDING_SUCCESS, SAMPLE_ID,
                List.of(new XorMappedAddress(sample.address()))).encodeSigned(PASSWORD);
            int attributeLength = sample.address().getAddress().getAddress().length + 8;
            assertArrayEquals(Arrays.copyOfRange(sample.bytes(), 36, 36 + attributeLength),
                Arrays.copyOfRange(written, 20, 20 + attributeLength));
        }
    }

    @Test
    void readsWhatItWrites() {
        TransactionId id = new TransactionId(0x0123456789abcdefL, 0x76543210);
        StunMessage request = new StunMessage(Type.BINDING_REQUEST, id, List.of(
            new Username("abcdefgh:ijk"), new Priority(0xffff_ffffL), new UseCandidate(),
            new IceControlling(-2)));
        Received signed = read(request.encodeSigned(PASSWORD));
        assertEquals(request, signed.message());
        assertTrue(signed.fingerprinted());
        assertTrue(signed.signedWith(PASSWORD));
        assertFalse(signed.signedWith("another password"));

        Received unsigned = read(request.encode());
        assertEquals(request, unsigned.message());
        assertTrue(unsigned.fingerprinted());
        assertFalse(unsigned.signed());
        assertFalse(unsigned.signedWith(PASSWORD));

        for (StunMessage response : List.of(
            new StunMessage(Type.BINDING_ERROR, id, List.of(new ErrorCode(401, "Unauthorized"))),
            new StunMessage(Type.BINDING_ERROR, id, List.of(new ErrorCode(487, "Role Conflict"))),
            new StunMessage(Type.BINDING_ERROR, id, List.of(new ErrorCode(420, "Unknown Attribute"),
                new UnknownAttributes(List.of(0x0003, 0x0010, 0x7fff)))),
            new StunMessage(Type.BINDING_SUCCESS, id, List.of(new XorMappedAddress(SAMPLE_IPV6))),
            new StunMessage(Type.BINDING_INDICATION, id, List.of()))) {
            assertEquals(response, read(response.encodeSigned(PASSWORD)).message());
        }
    }

    @Test
    void ice4jReadsWhatItWrites() throws Exception {
        TransactionId id = new TransactionId(0x0123456789abcdefL, 0x76543210);
        for (InetSocketAddress address : List.of(SAMPLE_IPV4, SAMPLE_IPV6)) {
            byte[] written = new StunMessage(Type.BINDING_SUCCESS, id, List.of(new XorMappedAddress(address)))
                .encodeSigned(PASSWORD);
            // ice4j refuses a message whose FINGERPRINT is wrong.
            Message read = Message.decode(written, 0, written.length);
            assertEquals(Message.BINDING_SUCCESS_RESPONSE, read.getMessageType());
            byte[] idBytes = ByteBuffer.allocate(12).putLong(id.high()).putInt(id.low()).array();
            assertArrayEquals(idBytes, read.getTransactionID());
            var mapped = (XorMappedAddressAttribute) read.getAttribute(Attribute.XOR_MAPPED_ADDRESS);
            var ice4jAddress = mapped.getAddress(idBytes);
            assertEquals(address, new InetSocketAddress(ice4jAddress.getAddress(), ice4jAddress.getPort()));
            assertTrue(read.containsAttribute(Attribute.MESSAGE_INTEGRITY));
        }

        byte[] written = new StunMessage(Type.BINDING_ERROR, id, List.of(new ErrorCode(420, "Unknown Attribute"),
            new UnknownAttributes(List.of(0x0003, 0x0010, 0x7fff)))).encodeSigned(PASSWORD);
        Message read = Message.decode(written, 0, written.length);
        assertEquals(Message.BINDING_ERROR_RESPONSE, read.getMessageType());
        var error = (ErrorCodeAttribute) read.getAttribute(Attribute.ERROR_CODE);
        assertEquals(420, error.getErrorCode());
        assertEquals("Unknown Attribute", error.getReasonPhrase());
        var unknown = (UnknownAttributesAttribute) read.getAttribute(Attribute.UNKNOWN_ATTRIBUTES);
        assertEquals(List.of(0x0003, 0x0010, 0x7fff),
            IntStream.range(0, unknown.getAttributeCount()).mapToObj(i -> (int) unknown.getAttribute(i)).toList());
    }

    @Test
    void textThatIsNotUtf8IsMalformed() {
        // A USERNAME, then an ERROR-CODE reason, of one byte: "a" is UTF-8, 0xff and 0x80 are not.
        String request = "00010008" + "2112a442" + "000000000000000000000001" + "00060001%s000000";
        String error = "0111000c" + "2112a442" + "000000000000000000000001" + "0009000500000401%s000000";
        assertEquals(List.of(new Username("a")), read(HexFormat.of().parseHex(request.formatted("61")))
            .message().attributes());
        assertEquals(List.of(new ErrorCode(401, "a")), read(HexFormat.of().parseHex(error.formatted("61")))
            .message().attributes());
        for (String notUtf8 : List.of("ff", "80")) {
            for (String message : List.of(request, error)) {
                byte[] bytes = HexFormat.of().parseHex(message.formatted(notUtf8));
                assertEquals(Optional.empty(), StunMessage.decode(bytes, 0, bytes.length));
            }
        }
    }

    @Test
    void namesTheAttributesItCannotReadThatMustBeUnderstood() {
        // Unsigned and without FINGERPRINT: CHANGE-REQUEST (0x0003), which must be understood, and 0x8001, which need not.
        byte[] message = HexFormat.of().parseHex("00010010" + "2112a442" + "000000000000000000000001"
            + "0003000400000000" + "8001000400000000");
        Received received = read(message);
        assertEquals(List.of(), received.message().attributes());
        assertEquals(List.of(0x0003), received.unknownRequired());
        assertFalse(received.fingerprinted());
        assertFalse(received.signed());
    }

    @Test
    void onlyFingerprintCountsAfterMessageIntegrity() {
        byte[] message = HexFormat.of().parseHex("00010028" + "2112a442" + "000000000000000000000001"
            + "0006000161000000"
            + "00080014" + "0000000000000000000000000000000000000000"
            + "002400040000002a");
        Received received = read(message);
        assertEquals(List.of(new Username("a")), received.message().attributes());
        assertTrue(received.signed());
        assertFalse(received.signedWith(PASSWORD));
    }

    @Test
    void garbageIsEmptyAndNeverAnException() {
        for (byte[] sample : List.of(SAMPLE_REQUEST, SAMPLE_IPV4_RESPONSE, SAMPLE_IPV6_RESPONSE)) {
            for (int length = 0; length < sample.length; length++) {
                assertEquals(Optional.empty(), StunMessage.decode(sample, 0, length), "first " + length + " bytes");
            }
            assertEquals(Optional.empty(), StunMessage.decode(sample, 1, sample.length));
            assertEquals(Optional.empty(), StunMessage.decode(sample, -1, sample.length));
        }

        // Samples with a few bytes changed, often in the lengths that say where attributes end.
        Random random = new Random(5769);
        List<byte[]> samples = List.of(SAMPLE_REQUEST, SAMPLE_IPV4_RESPONSE, SAMPLE_IPV6_RESPONSE,
            HexFormat.of().parseHex("00010028" + "2112a442" + "000000000000000000000001"
                + "0006000161000000" + "00080014" + "0000000000000000000000000000000000000000"
                + "002400040000002a"));
        for (int i = 0; i < 100_000; i++) {
            byte[] sample = samples.get(random.nextInt(samples.size()));
            byte[] changed = Arrays.copyOf(sample, sample.length - 4 * random.nextInt(3));
            for (int changes = 1 + random.nextInt(3); changes > 0; changes--) {
                int at = random.nextBoolean() ? 2 + random.nextInt(2) : random.nextInt(changed.length);
                changed[at] = (byte) random.nextInt(256);
            }
            StunMessage.decode(changed, 0, changed.length).ifPresent(r -> r.signedWith(PASSWORD));
        }
        for (int i = 0; i < 100_000; i++) {
            byte[] noise = new byte[random.nextInt(120)];
            random.nextBytes(noise);
            StunMessage.decode(noise, 0, noise.length);
        }
    }

    private static Received read(byte[] message) {
        return StunMessage.decode(message, 0, message.length).orElseThrow();
    }
}
