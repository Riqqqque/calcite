package org.calcite.bedrock;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.DefaultThreadFactory;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.cloudburstmc.netty.channel.nethernet.AddressSource;
import org.cloudburstmc.netty.channel.nethernet.NetherNetChannel;
import org.cloudburstmc.netty.channel.nethernet.NetherNetChannelFactory;
import org.cloudburstmc.netty.channel.nethernet.SourcedAddress;
import org.cloudburstmc.netty.channel.nethernet.config.NetherChannelOption;
import org.cloudburstmc.netty.channel.nethernet.signaling.NetherNetDiscoverySignaling;
import org.cloudburstmc.netty.channel.nethernet.signaling.PongData;
import org.cloudburstmc.netty.util.nethernet.PlayerInfo;
import org.cloudburstmc.netty.util.nethernet.TokenTrust;
import org.cloudburstmc.netty.util.nethernet.TransportIdentityBinding;
import org.geysermc.geyser.GeyserImpl;
import org.geysermc.geyser.api.network.AuthType;
import org.geysermc.geyser.configuration.GeyserConfig;
import org.geysermc.geyser.network.bedrock.GameProtocol;
import org.geysermc.geyser.network.bedrock.nethernet.NetherNetChannelInitialiser;

/** Optional second entrance to the same Geyser instance for direct LAN joins. */
final class LanDiscovery implements AutoCloseable {
    static final int DISCOVERY_PORT = 7551;
    private final GuardedSignaling signaling;
    private final NetherNetChannelInitialiser initializer;
    private final MultiThreadIoEventLoopGroup io;
    private Channel server;
    private boolean closed;

    /** The caller must explicitly enable discovery for private LAN access. */
    static LanDiscovery start(GeyserImpl core, String privateBind, int mediaPort,
                              String title, String subtitle, PlayerCounts counts) throws Exception {
        var config = core.config();
        var listener = config.bedrock();
        var network = config.advanced().bedrock();
        if (!core.isEnabled() || core.isShuttingDown() || core.getNetherNetServer() == null ||
                GameProtocol.DEFAULT_BEDROCK_PROTOCOL != 2259 ||
                (config.java().authType() != AuthType.FLOODGATE && config.java().authType() != AuthType.ONLINE) ||
                listener.transport() != GeyserConfig.BedrockConfig.Transport.NETHERNET ||
                !listener.address().equals(privateBind) || listener.webrtcPort() != 0 ||
                listener.signaling().mode() != GeyserConfig.SignalingConfig.Mode.BUILTIN ||
                listener.signaling().stunDiscovery() || !network.validateBedrockLogin() ||
                network.useWaterdogpeForwarding() || network.preferSignalingProxyAddress() ||
                !network.signalingTrustedProxies().isEmpty() || !network.webrtcProxyProtocolRelays().isEmpty() ||
                !network.haproxyProtocolWhitelistedIps().isEmpty() || config.advanced().java().useHaproxyProtocol()) {
            throw new IllegalStateException("LAN discovery requires a direct, authenticated private listener");
        }
        validatePorts(listener.port(), mediaPort);
        if (!label(title) || title.isBlank() || !label(subtitle)) {
            throw new IllegalArgumentException("Invalid LAN title or subtitle");
        }
        var lan = Subnet.forInterface(privateBind);
        var discovery = new LanDiscovery(core, lan, title, subtitle, counts);
        try {
            discovery.bind(lan.host(), mediaPort);
            return discovery;
        } catch (Exception | Error failure) {
            discovery.close();
            throw failure;
        }
    }

    private static boolean label(String text) {
        return text != null && text.getBytes(StandardCharsets.UTF_8).length <= 128 &&
                text.chars().noneMatch(Character::isISOControl);
    }

    static void validatePorts(int gamePort, int mediaPort) {
        if (gamePort < 1 || gamePort > 65535 || gamePort == DISCOVERY_PORT ||
                mediaPort < 1024 || mediaPort > 65535 || mediaPort == DISCOVERY_PORT || mediaPort == gamePort) {
            throw new IllegalArgumentException("Choose separate Bedrock, discovery and LAN media ports");
        }
    }

    static PongData advertisement(String title, String subtitle, int players, int maximum) {
        // Cloudburst's builder defaults to an older protocol than this preview.
        return new PongData.Builder().setServerName(title).setLevelName(subtitle)
                .setProtocol(2259).setVersion("26.71")
                .setPlayerCount(players).setMaxPlayerCount(maximum)
                .setOnlineAuth(true).setSelfSignedAuth(false).build();
    }

    private LanDiscovery(GeyserImpl core, Subnet lan, String title, String subtitle, PlayerCounts counts) {
        signaling = new GuardedSignaling(lan);
        var pings = new Budget(16);
        signaling.setMotdProvider((id, peer, info) -> {
            if (!signaling.accepting || !lan.allows(peer) || !pings.take(System.nanoTime())) return null;
            var snapshot = counts.current(core.onlineConnectionsCount());
            return advertisement(title, subtitle, snapshot.online(), snapshot.maximum());
        });
        initializer = new NetherNetChannelInitialiser(core) {
            @Override protected void preInitChannel(Channel channel) {
                channel.pipeline().addLast("lan-peer", new PeerGate(lan, () -> signaling.accepting));
                super.preInitChannel(channel);
            }
        };
        io = new MultiThreadIoEventLoopGroup(1, new DefaultThreadFactory("Bedrock LAN", true),
                NioIoHandler.newFactory());
    }

    static final class PeerGate extends ChannelInboundHandlerAdapter {
        private final Subnet lan;
        private final BooleanSupplier accepting;

        PeerGate(Subnet lan, BooleanSupplier accepting) {
            this.lan = lan;
            this.accepting = accepting;
        }

        @Override public void channelActive(ChannelHandlerContext context) {
            if (!accepting.getAsBoolean() || !(context.channel() instanceof NetherNetChannel client) ||
                    !lan.direct(client.signaledAddress(), client.mediaAddress(),
                            TransportIdentityBinding.state(client))) {
                context.close();
                return;
            }
            // Continue to Geyser's connection gate and normal signed Bedrock login.
            context.pipeline().remove(this);
            context.fireChannelActive();
        }

        @Override public void channelRead(ChannelHandlerContext context, Object packet) {
            // Cloudburst can drain early packets immediately after firing channelActive.
            // Only an accepted peer removes this gate from the pipeline.
            ReferenceCountUtil.release(packet);
        }
    }

    private void bind(InetAddress host, int mediaPort) throws InterruptedException {
        var opening = new ServerBootstrap().group(io)
                .channelFactory(NetherNetChannelFactory.server(signaling))
                .option(NetherChannelOption.NETHER_SERVER_ICE_ADDRESS, new InetSocketAddress(host, mediaPort))
                .option(NetherChannelOption.NETHER_SERVER_PREFER_PROXIED_ADDRESS, false)
                .childHandler(initializer).bind(new InetSocketAddress(host, DISCOVERY_PORT));
        server = opening.channel();
        if (!opening.await(8, TimeUnit.SECONDS) || !opening.isSuccess() || !signaling.isActive()) {
            throw new IllegalStateException("Unable to open LAN discovery");
        }
        signaling.accepting = true;
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        signaling.accepting = false;
        try {
            if (server != null) server.close();
        } finally {
            try {
                signaling.close();
            } finally {
                io.shutdownGracefully(0, 2, TimeUnit.SECONDS);
                initializer.getEventLoopGroup().shutdownGracefully(0, 2, TimeUnit.SECONDS);
            }
        }
    }

    private static final class GuardedSignaling extends NetherNetDiscoverySignaling {
        private final Subnet lan;
        private final Budget joins = new Budget(8);
        private volatile boolean accepting;

        GuardedSignaling(Subnet lan) {
            this.lan = lan;
            setTokenTrust(TokenTrust.MINECRAFT_AUTH);
        }

        @Override public void setNewConnectionHandler(NewConnectionHandler next) {
            // Cloudburst validates signed SDP before this callback. Unsigned offers arrive
            // with no PlayerInfo. Never construct or substitute a transport identity.
            super.setNewConnectionHandler((id, sender, offer, source, player) -> {
                if (accepting && lan.verified(source, sender, player) && joins.take(System.nanoTime())) {
                    next.onConnect(id, sender, offer, source, player);
                }
            });
        }
    }

    record Subnet(InetAddress host, int prefix) {
        Subnet {
            if (!(host instanceof Inet4Address) || !host.isSiteLocalAddress() || prefix < 8 || prefix > 30) {
                throw new IllegalArgumentException("Choose a private IPv4 LAN interface");
            }
        }

        static Subnet forInterface(String literal) throws SocketException, UnknownHostException {
            if (!literal.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) {
                throw new IllegalArgumentException("Specify a private IPv4 interface");
            }
            byte[] bytes = new byte[4];
            int index = 0;
            for (String part : literal.split("\\.")) bytes[index++] = (byte) Integer.parseInt(part);
            InetAddress address = InetAddress.getByAddress(bytes);
            if (!address.getHostAddress().equals(literal)) throw new IllegalArgumentException("Invalid private address");
            NetworkInterface device = NetworkInterface.getByInetAddress(address);
            if (device != null && device.isUp() && !device.isLoopback() && !device.isPointToPoint()) {
                for (var link : device.getInterfaceAddresses()) {
                    if (link.getAddress().equals(address) && link.getBroadcast() != null) {
                        return new Subnet(address, link.getNetworkPrefixLength());
                    }
                }
            }
            throw new IllegalArgumentException("No active LAN interface");
        }

        boolean allows(InetSocketAddress peer) {
            if (peer == null || peer.getPort() == 0 || !(peer.getAddress() instanceof Inet4Address address) ||
                    !address.isSiteLocalAddress() || host.equals(address)) return false;
            int mask = -1 << (32 - prefix);
            int local = ByteBuffer.wrap(host.getAddress()).getInt();
            int remote = ByteBuffer.wrap(address.getAddress()).getInt();
            return (local & mask) == (remote & mask) && (remote & ~mask) != 0 && (remote & ~mask) != ~mask;
        }

        private boolean directSource(SourcedAddress source, AddressSource expected) {
            return source != null && source.source() == expected && source.via() == null && allows(source.address());
        }

        boolean verified(SourcedAddress signal, String sender, PlayerInfo player) {
            return directSource(signal, AddressSource.SIGNALING_LAN) && player != null && player.claims() != null &&
                    player.xuid() != null && !player.xuid().isBlank() && sender != null &&
                    sender.equals(player.networkId()) && signal.address().equals(player.remoteAddress());
        }

        boolean direct(SourcedAddress signal, SourcedAddress media, TransportIdentityBinding.State binding) {
            return binding == TransportIdentityBinding.State.PENDING &&
                    directSource(signal, AddressSource.SIGNALING_LAN) && directSource(media, AddressSource.ICE) &&
                    signal.address().getAddress().equals(media.address().getAddress());
        }
    }

    /** A global budget bounds responses without keeping a list of requesting addresses. */
    static final class Budget {
        private final int maximum;
        private long start;
        private int used;

        Budget(int maximum) {
            this.maximum = maximum;
        }

        synchronized boolean take(long now) {
            if (used == 0 || now - start >= TimeUnit.SECONDS.toNanos(1)) {
                start = now;
                used = 0;
            }
            if (used >= maximum) return false;
            used++;
            return true;
        }
    }
}
