package org.calcite.bedrock;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;
import org.cloudburstmc.netty.channel.nethernet.AddressSource;
import org.cloudburstmc.netty.channel.nethernet.SourcedAddress;
import org.cloudburstmc.netty.util.nethernet.TransportIdentityBinding.State;

/** Pure policy and advertisement checks. No network listener or account is needed. */
public final class LanDiscoveryTest {
    private static int checks;

    private static void check(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
        checks++;
    }

    private static void invalid(Runnable action, String description) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            checks++;
            return;
        }
        throw new AssertionError(description);
    }

    private static InetSocketAddress host(int subnet, int last, int port) throws Exception {
        return new InetSocketAddress(InetAddress.getByAddress(
                new byte[] {10, 90, (byte) subnet, (byte) last}), port);
    }

    public static void main(String[] args) throws Exception {
        var local = host(3, 1, 19132);
        var peer = host(3, 2, 41000);
        var media = host(3, 2, 45000);
        var neighbor = host(3, 3, 45000);
        var lan = new LanDiscovery.Subnet(local.getAddress(), 24);
        check(lan.allows(peer), "on-link client");
        check(!lan.allows(host(3, 2, 0)), "no zero port");
        check(!lan.allows(local), "the listener is not an external LAN peer");
        check(!lan.allows(host(3, 0, 41000)), "network address");
        check(!lan.allows(host(3, 255, 41000)), "broadcast address");
        check(!lan.allows(host(4, 2, 41000)), "another subnet");
        check(!lan.allows(null), "missing address");
        check(!lan.allows(InetSocketAddress.createUnresolved("host.invalid", 41000)), "no DNS");
        check(!lan.allows(new InetSocketAddress(InetAddress.getByAddress(new byte[16]), 41000)), "IPv6");
        check(!lan.allows(new InetSocketAddress(41000)), "wildcard peer");
        var loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        var reserved = InetAddress.getByAddress(new byte[] {(byte) 192, 0, 2, 1});
        invalid(() -> new LanDiscovery.Subnet(loopback, 24), "loopback bind");
        invalid(() -> new LanDiscovery.Subnet(reserved, 24), "non-private bind");
        invalid(() -> new LanDiscovery.Subnet(local.getAddress(), 0), "zero prefix");
        invalid(() -> new LanDiscovery.Subnet(local.getAddress(), 31), "point-to-point");
        var narrow = new LanDiscovery.Subnet(local.getAddress(), 30);
        check(narrow.allows(peer) && !narrow.allows(neighbor), "small subnet boundary");

        var signal = new SourcedAddress(peer, AddressSource.SIGNALING_LAN, null);
        var ice = new SourcedAddress(media, AddressSource.ICE, null);
        check(lan.direct(signal, ice, State.PENDING), "same private device, distinct ICE port");
        check(!lan.direct(signal, ice, State.NONE), "no transport binding");
        check(!lan.direct(signal, ice, State.REJECTED), "invalid identity");
        check(!lan.direct(signal, ice, State.ACCEPTED), "unexpected prior use");
        check(!lan.direct(signal, null, State.PENDING), "no ICE endpoint");
        check(!lan.direct(null, ice, State.PENDING), "no discovery source");
        check(!lan.direct(signal, new SourcedAddress(neighbor, AddressSource.ICE, null), State.PENDING),
                "other device selected for media");
        check(!lan.direct(signal, new SourcedAddress(media, AddressSource.TURN, null), State.PENDING),
                "relayed media");
        check(!lan.direct(signal, new SourcedAddress(media, AddressSource.ICE, neighbor), State.PENDING),
                "proxy address");
        check(!lan.direct(new SourcedAddress(peer, AddressSource.SIGNALING, null), ice, State.PENDING),
                "different signaling transport");
        check(!lan.direct(new SourcedAddress(peer, AddressSource.SIGNALING_LAN, neighbor), ice, State.PENDING),
                "proxied discovery");
        check(!lan.verified(signal, "0", null), "missing authenticated sender");
        check(!lan.verified(null, null, null), "no identity material");

        // An ordinary embedded Netty channel has no authenticated NetherNet peer.
        // Exercise both the buffered data and the active event without opening any socket.
        var early = Unpooled.buffer(1).writeByte(1);
        var channel = new EmbeddedChannel(new ChannelInboundHandlerAdapter() {
            @Override public void channelActive(ChannelHandlerContext context) {
                context.fireChannelRead(early);
                context.fireChannelActive();
            }
        }, new LanDiscovery.PeerGate(lan, () -> true), new ChannelInboundHandlerAdapter() {
            @Override public void channelActive(ChannelHandlerContext context) {
                throw new AssertionError("unverified peer entered Geyser");
            }
        });
        channel.checkException();
        check(!channel.isOpen(), "ordinary channel blocked");
        check(early.refCnt() == 0, "pre-auth data released");
        check(!channel.finishAndReleaseAll(), "no data reached the login pipeline");

        LanDiscovery.validatePorts(19132, 19133);
        invalid(() -> LanDiscovery.validatePorts(7551, 19133), "discovery occupied");
        invalid(() -> LanDiscovery.validatePorts(19132, 7551), "media collides with discovery");
        invalid(() -> LanDiscovery.validatePorts(19132, 19132), "media collides with game");
        invalid(() -> LanDiscovery.validatePorts(19132, 0), "ephemeral media");
        invalid(() -> LanDiscovery.validatePorts(19132, 65536), "invalid media");

        var budget = new LanDiscovery.Budget(2);
        long time = Long.MAX_VALUE - 4;
        check(budget.take(time) && budget.take(time), "initial discovery budget");
        check(!budget.take(time + 1), "discovery over budget");
        check(!budget.take(time + TimeUnit.SECONDS.toNanos(1) - 1), "still throttled across wraparound");
        check(budget.take(time + TimeUnit.SECONDS.toNanos(1)), "reset discovery budget");

        var pong = LanDiscovery.advertisement("Private world", "Survival", 2, 20);
        check(pong.protocol() == 2259 && "26.71".equals(pong.version()), "pinned Bedrock version");
        check(pong.onlineAuth() && !pong.selfSignedAuth(), "online accounts only");
        check(pong.playerCount() == 2 && pong.maxPlayerCount() == 20, "no synthetic players");
        check(pong.serverName().equals("Private world") && pong.levelName().equals("Survival"), "world name");
        check(pong.transportLayer() == 2 && pong.connectionType() == 4 && pong.dataVersion() == 7,
                "preview LAN data format");
        check(!pong.nonce().isEmpty(), "LAN pong nonce");
        System.out.println("Passed " + checks + " offline LAN discovery checks");
    }
}
