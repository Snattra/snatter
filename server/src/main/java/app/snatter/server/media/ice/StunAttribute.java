package app.snatter.server.media.ice;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Objects;

/**
 * The STUN attributes ICE lite reads and writes (RFC 8489 §14, RFC 8445
 * §16.1). MESSAGE-INTEGRITY and FINGERPRINT are not among them:
 * {@link StunMessage} adds and checks those itself.
 */
public sealed interface StunAttribute {

    /** Who a check is for and from: the receiver's ufrag, a colon, and the sender's. */
    record Username(String value) implements StunAttribute {

        public Username {
            Objects.requireNonNull(value);
        }
    }

    /** The priority the sender's address would have as a peer-reflexive candidate: 32 bits, unsigned. */
    record Priority(long value) implements StunAttribute {

        public Priority {
            if (value < 0 || value > 0xFFFF_FFFFL) {
                throw new IllegalArgumentException("Not a 32-bit priority: " + value);
            }
        }
    }

    /** The controlling agent nominates the pair the check is sent on. */
    record UseCandidate() implements StunAttribute {
    }

    /** The sender is the controlled agent; the tie-breaker settles a role conflict. */
    record IceControlled(long tieBreaker) implements StunAttribute {
    }

    /** The sender is the controlling agent; the tie-breaker settles a role conflict. */
    record IceControlling(long tieBreaker) implements StunAttribute {
    }

    /** In a success response: the address the request came from. */
    record XorMappedAddress(InetSocketAddress address) implements StunAttribute {

        public XorMappedAddress {
            if (address.isUnresolved()) {
                throw new IllegalArgumentException("Not an address: " + address);
            }
        }
    }

    /** In an error response: the code, 300 to 699, and why. */
    record ErrorCode(int code, String reason) implements StunAttribute {

        public ErrorCode {
            if (code < 300 || code > 699) {
                throw new IllegalArgumentException("Not an error code: " + code);
            }
            Objects.requireNonNull(reason);
        }
    }

    /** In a 420 response: the request's attributes that had to be understood and were not. */
    record UnknownAttributes(List<Integer> types) implements StunAttribute {

        public UnknownAttributes {
            types = List.copyOf(types);
            for (int type : types) {
                if (type < 0 || type > 0xFFFF) {
                    throw new IllegalArgumentException("Not an attribute type: " + type);
                }
            }
        }
    }
}
