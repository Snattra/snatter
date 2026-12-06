package app.snatter.server.media.ice;

/** The 96 bits that tie a STUN response to its request (RFC 8489 §5). */
public record TransactionId(long high, int low) {
}
