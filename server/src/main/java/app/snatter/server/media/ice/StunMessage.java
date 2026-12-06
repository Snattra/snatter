package app.snatter.server.media.ice;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * A STUN message of the Binding method, the only one ICE uses (RFC 8489,
 * RFC 8445 §7). Encoded, it always ends in FINGERPRINT, which ICE requires
 * and which tells STUN apart from the other traffic on the port.
 */
public record StunMessage(Type type, TransactionId transactionId, List<StunAttribute> attributes) {

    public enum Type {
        BINDING_REQUEST(0x0001),
        BINDING_INDICATION(0x0011),
        BINDING_SUCCESS(0x0101),
        BINDING_ERROR(0x0111);

        final int code;

        Type(int code) {
            this.code = code;
        }

        static Optional<Type> of(int code) {
            return Arrays.stream(values()).filter(t -> t.code == code).findFirst();
        }
    }

    public StunMessage {
        Objects.requireNonNull(type);
        Objects.requireNonNull(transactionId);
        attributes = List.copyOf(attributes);
    }

    /** The first attribute of the kind, which is the one that counts (RFC 8489 §14). */
    public <T extends StunAttribute> Optional<T> first(Class<T> kind) {
        return attributes.stream().filter(kind::isInstance).map(kind::cast).findFirst();
    }

    /** Encoded without MESSAGE-INTEGRITY, as a 400 or 401 response must be (RFC 8489 §9.1.3). */
    public byte[] encode() {
        return StunCodec.encode(this, null);
    }

    /**
     * Encoded with MESSAGE-INTEGRITY keyed with an ICE password, the short-term
     * credential of RFC 8489 §9.1. Its characters need no preparation (RFC 8839 §5.4).
     */
    public byte[] encodeSigned(String password) {
        if (password.isEmpty()) {
            throw new IllegalArgumentException("No password to sign with");
        }
        return StunCodec.encode(this, password);
    }

    /**
     * Reads a datagram. Empty unless it is a well-formed Binding message whose
     * FINGERPRINT, if it has one, is right. Garbage of any kind is empty, never
     * an exception.
     */
    public static Optional<Received> decode(byte[] datagram, int offset, int length) {
        return StunCodec.decode(datagram, offset, length);
    }

    /** A message as it arrived: what it says, and what it takes to tell whether it can be trusted. */
    public static final class Received {

        private final StunMessage message;
        private final byte[] bytes;
        private final int integrityAt;
        private final boolean fingerprinted;
        private final List<Integer> unknownRequired;

        Received(StunMessage message, byte[] bytes, int integrityAt, boolean fingerprinted,
                 List<Integer> unknownRequired) {
            this.message = message;
            this.bytes = bytes;
            this.integrityAt = integrityAt;
            this.fingerprinted = fingerprinted;
            this.unknownRequired = List.copyOf(unknownRequired);
        }

        public StunMessage message() {
            return message;
        }

        /** Whether it ended in a FINGERPRINT, which was right, or it would not have been read. */
        public boolean fingerprinted() {
            return fingerprinted;
        }

        /** Whether it carries MESSAGE-INTEGRITY at all. */
        public boolean signed() {
            return integrityAt >= 0;
        }

        /** Whether its MESSAGE-INTEGRITY proves the sender knows the password. */
        public boolean signedWith(String password) {
            return signed() && !password.isEmpty() && StunCodec.integrityValid(bytes, integrityAt, password);
        }

        /**
         * Attributes it carries that this code does not read and that the
         * sender requires be understood (types below 0x8000, RFC 8489 §14). A
         * request with any is not acted on, but answered 420 with
         * {@link StunAttribute.UnknownAttributes} naming them.
         */
        public List<Integer> unknownRequired() {
            return unknownRequired;
        }
    }
}
