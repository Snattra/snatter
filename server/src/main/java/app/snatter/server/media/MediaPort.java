package app.snatter.server.media;

import io.quarkus.runtime.Startup;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import org.ice4j.StackProperties;
import org.ice4j.Transport;
import org.ice4j.TransportAddress;
import org.ice4j.ice.harvest.AbstractUdpListener;
import org.ice4j.ice.harvest.CandidateHarvester;
import org.ice4j.ice.harvest.SinglePortUdpHarvester;
import org.ice4j.ice.harvest.StaticMappingCandidateHarvester;
import org.jboss.logging.Logger;

/**
 * The one UDP port all voice travels through. Every connection runs its ICE
 * checks and media over it, told apart by their ICE credentials, so whoever
 * runs the server opens one port however many people talk.
 */
@ApplicationScoped
@Startup
public class MediaPort {

    private static final Logger LOG = Logger.getLogger(MediaPort.class);

    /** One socket per address of the machine, all on the port. */
    private final List<SinglePortUdpHarvester> sockets;
    /** The sockets, and the configured address in front of them. */
    private final List<CandidateHarvester> harvesters = new ArrayList<>();

    public MediaPort(MediaConfig config) {
        configureIce4j();
        sockets = open(config.port());
        harvesters.addAll(sockets);
        config.address().ifPresent(this::standInFront);
        LOG.infof("Voice on UDP %s%s", sockets.stream().map(SinglePortUdpHarvester::getLocalAddress).toList(),
            config.address().map(address -> ", reached at " + address).orElse(""));
    }

    /**
     * Offers the address people reach the port at in front of each socket of
     * its family, IPv4 or IPv6, each of its addresses if it is a name. One it
     * cannot use is an error in the log rather than a server that does not
     * start, as chat works without voice: a name that does not resolve, or an
     * address of a family the port has no socket of, as on a container network
     * without IPv6. Voice then offers only the machine's own addresses.
     */
    private void standInFront(String address) {
        InetAddress[] reached;
        try {
            reached = InetAddress.getAllByName(address);
        } catch (UnknownHostException e) {
            LOG.errorf("Voice cannot be offered at %s: it does not resolve", address);
            return;
        }
        boolean any = false;
        for (InetAddress one : reached) {
            any |= standInFront(one);
        }
        if (!any) {
            LOG.errorf("Voice cannot be offered at %s: the voice port has no socket of its address family (%s);"
                + " set SNATTER_MEDIA_ADDRESS to an address of a family it has", address,
                Arrays.stream(reached).map(one -> one instanceof Inet6Address ? "IPv6" : "IPv4").distinct().toList());
        }
    }

    /** Offers the address in front of each socket of its family, and says whether there was one. A socket on the address itself needs no stand-in. */
    private boolean standInFront(InetAddress reached) {
        boolean sameFamily = false;
        for (SinglePortUdpHarvester socket : sockets) {
            TransportAddress local = socket.getLocalAddress();
            if (local.getAddress().getClass() == reached.getClass()) {
                sameFamily = true;
                if (!local.getAddress().equals(reached)) {
                    harvesters.add(new StaticMappingCandidateHarvester(
                        new TransportAddress(reached, local.getPort(), Transport.UDP), local));
                }
            }
        }
        return sameFamily;
    }

    /**
     * Opens the port on every address of the machine that it can. An address
     * it cannot open is a warning, as it may be one nobody uses; none at all
     * fails the start.
     */
    private static List<SinglePortUdpHarvester> open(int port) {
        List<SinglePortUdpHarvester> opened = new ArrayList<>();
        for (TransportAddress address : AbstractUdpListener.getAllowedAddresses(port)) {
            try {
                opened.add(new SinglePortUdpHarvester(address));
            } catch (IOException e) {
                LOG.warnf("Could not open UDP %s for voice: %s", address, e.getMessage());
            }
        }
        if (opened.isEmpty()) {
            throw new IllegalStateException("Could not open UDP port " + port + " for voice on any address");
        }
        return opened;
    }

    /**
     * ice4j reads its settings from system properties when its classes
     * first load, so they are set before anything touches it.
     */
    private static void configureIce4j() {
        // Never reachable from another machine.
        System.setProperty("ice4j.harvest.use-link-local-addresses", "false");
        // Otherwise ice4j asks the EC2 metadata address whether it runs on AWS, at every start.
        System.setProperty("ice4j.harvest.mapping.aws.enabled", "false");
        // A check must be signed with the session's password (RFC 8445 §7.3, RFC 8489 §9.1.3), or anyone who
        // saw a check's USERNAME could become the session's path. Browsers sign every check.
        System.setProperty(StackProperties.REQUIRE_MESSAGE_INTEGRITY, "true");
    }

    /** Starts the server's side of ICE for one more connection. */
    public IceConnection open() {
        return new IceConnection(harvesters);
    }

    @PreDestroy
    void close() {
        sockets.forEach(SinglePortUdpHarvester::close);
    }
}
