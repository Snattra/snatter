package app.snatter.server.media;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ThreadLocalRandom;

/** STUN messages built by hand (RFC 8489), as someone without the session's password could send them. */
final class StunPackets {

    static final int BINDING_REQUEST = 0x0001;
    static final int BINDING_ERROR = 0x0111;
    private static final int MAGIC_COOKIE = 0x2112A442;

    private StunPackets() {
    }

    /**
     * A Binding request that nominates its sender, as a browser's would, but
     * unsigned: USERNAME, PRIORITY, USE-CANDIDATE and ICE-CONTROLLING, and no
     * MESSAGE-INTEGRITY.
     */
    static byte[] unsignedCheck(String username) {
        byte[] name = username.getBytes(StandardCharsets.UTF_8);
        int padded = (name.length + 3) & ~3;
        int length = (4 + padded) + (4 + 4) + 4 + (4 + 8);
        ByteBuffer m = ByteBuffer.allocate(20 + length);
        m.putShort((short) BINDING_REQUEST).putShort((short) length).putInt(MAGIC_COOKIE).put(transactionId());
        m.putShort((short) 0x0006).putShort((short) name.length).put(name).position(m.position() + padded - name.length);
        m.putShort((short) 0x0024).putShort((short) 4).putInt(0x6e7f00ff);
        m.putShort((short) 0x0025).putShort((short) 0);
        m.putShort((short) 0x802A).putShort((short) 8).putLong(ThreadLocalRandom.current().nextLong());
        return m.array();
    }

    /**
     * A Binding success response to {@code check} that carries only
     * XOR-MAPPED-ADDRESS, for the IPv4 address the check came from, and no
     * MESSAGE-INTEGRITY.
     */
    static byte[] bareSuccess(byte[] check, InetSocketAddress from) {
        byte[] ip = from.getAddress().getAddress();
        ByteBuffer r = ByteBuffer.allocate(20 + 12);
        r.putShort((short) 0x0101).putShort((short) 12).putInt(MAGIC_COOKIE).put(check, 8, 12);
        r.putShort((short) 0x0020).putShort((short) 8).put((byte) 0).put((byte) 1)
            .putShort((short) (from.getPort() ^ (MAGIC_COOKIE >>> 16)))
            .putInt(ByteBuffer.wrap(ip).getInt() ^ MAGIC_COOKIE);
        return r.array();
    }

    /** The message type of a STUN message, such as {@link #BINDING_REQUEST}. */
    static int type(byte[] message) {
        return (message[0] & 0xff) << 8 | (message[1] & 0xff);
    }

    private static byte[] transactionId() {
        byte[] id = new byte[12];
        ThreadLocalRandom.current().nextBytes(id);
        return id;
    }
}
