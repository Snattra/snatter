package app.snatter.server.media;

import static java.util.concurrent.TimeUnit.SECONDS;
import static java.util.stream.Collectors.toSet;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import app.snatter.server.media.IceConnection.Candidate;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import org.ice4j.TransportAddress;
import org.ice4j.ice.CandidatePair;
import org.junit.jupiter.api.Test;

@QuarkusTest
class MediaPortTest {

    @Inject
    MediaPort port;

    @Test
    void aPeerFindsThePortAndWhatItSendsArrives() throws Exception {
        try (IceConnection server = port.open(); IcePeer peer = new IcePeer(server)) {
            server.start(peer.agent.getLocalUfrag(), peer.agent.getLocalPassword());
            CandidatePair pair = peer.connect();
            IceConnection.Path path = server.connected().toCompletableFuture().get(10, SECONDS);
            TransportAddress peerAddress = pair.getLocalCandidate().getTransportAddress();
            assertEquals(new InetSocketAddress(peerAddress.getAddress(), peerAddress.getPort()), path.remote());

            // Shaped like RTP, which is what will travel this way.
            byte[] sent = {(byte) 0x80, 111, 0, 1, 0, 0, 0, 0, 0, 0, 0, 42, 1, 2, 3};
            peer.component.getSocket().send(
                new DatagramPacket(sent, sent.length, pair.getRemoteCandidate().getTransportAddress()));
            byte[] buffer = new byte[1500];
            DatagramPacket received = new DatagramPacket(buffer, buffer.length);
            path.socket().setSoTimeout(5000);
            path.socket().receive(received);
            assertArrayEquals(sent, Arrays.copyOf(buffer, received.getLength()));
        }
    }

    @Test
    void aCheckWithoutThePasswordNeverBecomesThePath() throws Exception {
        try (IceConnection server = port.open(); DatagramSocket attacker = new DatagramSocket()) {
            // The victim answered: the server knows the victim's credentials, which the attacker does not.
            server.start("VICTIMUFRAG", "victim-password-nobody-else-knows");
            List<Integer> answers = impersonate(attacker, hostAddress(server), server.ufrag() + ":anything");

            assertEquals(List.of(StunPackets.BINDING_ERROR), answers);
            assertThrows(TimeoutException.class, () -> server.connected().toCompletableFuture().get(1, SECONDS));
        }
    }

    @Test
    void whatAnAddressTheChecksNeverFoundSendsDoesNotArrive() throws Exception {
        try (IceConnection server = port.open(); IcePeer peer = new IcePeer(server);
             DatagramSocket stranger = new DatagramSocket()) {
            server.start(peer.agent.getLocalUfrag(), peer.agent.getLocalPassword());
            CandidatePair pair = peer.connect();
            IceConnection.Path path = server.connected().toCompletableFuture().get(10, SECONDS);
            TransportAddress serverAddress = pair.getRemoteCandidate().getTransportAddress();
            InetSocketAddress to = new InetSocketAddress(serverAddress.getAddress(), serverAddress.getPort());

            // Whoever sees the peer's checks sees their USERNAME, but not the password that signs them.
            List<Integer> answers = impersonate(stranger, to, server.ufrag() + ":" + peer.agent.getLocalUfrag());
            assertEquals(List.of(StunPackets.BINDING_ERROR), answers);
            byte[] dtls = {0x16, (byte) 0xfe, (byte) 0xfd, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
            byte[] rtp = {(byte) 0x80, 111, 0, 1, 0, 0, 0, 0, 0, 0, 0, 7, 6, 6, 6};
            stranger.send(new DatagramPacket(dtls, dtls.length, to));
            stranger.send(new DatagramPacket(rtp, rtp.length, to));

            byte[] sent = {(byte) 0x80, 111, 0, 1, 0, 0, 0, 0, 0, 0, 0, 42, 1, 2, 3};
            peer.component.getSocket().send(new DatagramPacket(sent, sent.length, serverAddress));
            byte[] buffer = new byte[1500];
            DatagramPacket received = new DatagramPacket(buffer, buffer.length);
            path.socket().setSoTimeout(5000);
            path.socket().receive(received);
            assertArrayEquals(sent, Arrays.copyOf(buffer, received.getLength()));
        }
    }

    /**
     * Sends the server an unsigned check that nominates the sender, and for a
     * while answers whatever checks the server sends back with an unsigned
     * success. Returns the types of the messages the server sent.
     */
    private static List<Integer> impersonate(DatagramSocket socket, InetSocketAddress server, String username)
        throws Exception {
        byte[] check = StunPackets.unsignedCheck(username);
        socket.send(new DatagramPacket(check, check.length, server));
        socket.setSoTimeout(200);
        List<Integer> types = new ArrayList<>();
        byte[] in = new byte[1500];
        for (long until = System.nanoTime() + SECONDS.toNanos(3); System.nanoTime() < until; ) {
            DatagramPacket p = new DatagramPacket(in, in.length);
            try {
                socket.receive(p);
            } catch (SocketTimeoutException e) {
                continue;
            }
            int type = StunPackets.type(in);
            types.add(type);
            if (type == StunPackets.BINDING_REQUEST) {
                byte[] success = StunPackets.bareSuccess(in, (InetSocketAddress) p.getSocketAddress());
                socket.send(new DatagramPacket(success, success.length, p.getSocketAddress()));
            }
        }
        return types;
    }

    private static InetSocketAddress hostAddress(IceConnection server) {
        return server.candidates().stream()
            .filter(c -> c.type().equals("host") && c.address().getAddress() instanceof Inet4Address)
            .findFirst().orElseThrow().address();
    }

    @Test
    void theConfiguredAddressStandsInFrontOfEachSocketOfItsFamily() {
        try (IceConnection server = port.open()) {
            Set<InetSocketAddress> sockets = server.candidates().stream()
                .filter(c -> c.type().equals("host") && c.address().getAddress() instanceof Inet4Address)
                .map(Candidate::address)
                .collect(toSet());
            List<Candidate> reflexive = server.candidates().stream().filter(c -> c.type().equals("srflx")).toList();
            assertFalse(sockets.isEmpty());
            assertEquals(sockets, reflexive.stream().map(Candidate::related).collect(toSet()));
            for (Candidate c : reflexive) {
                assertEquals(new InetSocketAddress("203.0.113.7", c.related().getPort()), c.address());
            }
        }
    }
}
