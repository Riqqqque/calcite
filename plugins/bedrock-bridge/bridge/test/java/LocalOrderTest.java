package org.calcite.bedrock;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.local.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import net.kyori.adventure.key.Key;
import org.geysermc.geyser.session.GeyserSession;
import org.geysermc.geyser.translator.protocol.java.JavaSelectKnownPacksTranslator;
import org.geysermc.mcprotocollib.network.NetworkConstants;
import org.geysermc.mcprotocollib.auth.GameProfile;
import org.geysermc.mcprotocollib.protocol.packet.common.clientbound.ClientboundCustomPayloadPacket;
import org.geysermc.mcprotocollib.network.Session;
import org.geysermc.mcprotocollib.network.compression.*;
import org.geysermc.mcprotocollib.network.event.session.*;
import org.geysermc.mcprotocollib.network.netty.*;
import org.geysermc.mcprotocollib.network.packet.Packet;
import org.geysermc.mcprotocollib.network.session.NetworkSession;
import org.geysermc.mcprotocollib.protocol.*;
import org.geysermc.mcprotocollib.protocol.codec.MinecraftPacket;
import org.geysermc.mcprotocollib.protocol.data.ProtocolState;
import org.geysermc.mcprotocollib.protocol.data.game.KnownPack;
import org.geysermc.mcprotocollib.protocol.data.handshake.HandshakeIntent;
import org.geysermc.mcprotocollib.protocol.packet.common.clientbound.ClientboundKeepAlivePacket;
import org.geysermc.mcprotocollib.protocol.packet.common.serverbound.ServerboundKeepAlivePacket;
import org.geysermc.mcprotocollib.protocol.packet.configuration.clientbound.*;
import org.geysermc.mcprotocollib.protocol.packet.configuration.serverbound.ServerboundSelectKnownPacks;
import org.geysermc.mcprotocollib.protocol.packet.login.clientbound.*;
import org.geysermc.mcprotocollib.protocol.packet.login.serverbound.ServerboundLoginAcknowledgedPacket;
import static org.geysermc.mcprotocollib.protocol.data.ProtocolState.*;

// LocalChannel only. No sockets, login identity, game bootstrap or account services.
public final class LocalOrderTest {
    private final MinecraftProtocol protocol = new MinecraftProtocol();
    private final KnownPack core = new KnownPack("minecraft", "core", "26.4.1");
    private final List<String> trace = Collections.synchronizedList(new ArrayList<>());
    private static final byte[] BRAND = {7, 'C', 'a', 'l', 'c', 'i', 't', 'e'};
    private final CompletableFuture<Channel> accepted = new CompletableFuture<>();
    private final CompletableFuture<Void> offered = new CompletableFuture<>();
    private final CompletableFuture<Void> pong = new CompletableFuture<>();
    private final CompletableFuture<Void> selected = new CompletableFuture<>();
    private final EventLoop loop, peerLoop, player;
    private final boolean hold, compressed, gated;
    private final NetworkSession session;
    private BedrockInbox gate;
    private int attempts, inlineReads, brands, featurePackets, flushes;
    private boolean waited, sendingOpening;
    private int errors, errorsObserved, offers, replies, pongs, ackSent, acknowledgements;
    private volatile Throwable failure;

    LocalOrderTest(EventLoop loop, EventLoop peerLoop, EventLoop player, boolean hold, boolean compressed, boolean gated) {
        this.peerLoop = peerLoop;
        this.player = player;
        this.loop = loop;
        this.hold = hold;
        this.compressed = compressed;
        this.gated = gated;
        protocol.setUseDefaultListeners(false);
        protocol.setInboundState(LOGIN);
        protocol.setOutboundState(LOGIN);
        session = new NetworkSession(null, protocol, player) {
            @Override public void setAutoRead(boolean enabled) {
                if (enabled && getPacketProtocol().getInboundState() == CONFIGURATION
                        && getPacketProtocol().getOutboundState() == LOGIN)
                    attempts++;
                super.setAutoRead(enabled);
            }
            @Override public void exceptionCaught(ChannelHandlerContext ctx, Throwable t) { fail(t); }
        };
        session.setFlag(MinecraftConstants.SEND_BLANK_KNOWN_PACKS_RESPONSE, false);
        LoginTest.check(protocol.getCodec().getProtocolVersion() == 779, "protocol");
    }

    void fail(Throwable cause) {
        if (failure == null) failure = cause;
        accepted.completeExceptionally(cause);
        offered.completeExceptionally(cause);
        pong.completeExceptionally(cause);
        selected.completeExceptionally(cause);
    }

    ByteBuf frame(MinecraftPacket packet) { return frame(CONFIGURATION, packet); }

    ByteBuf frame(ProtocolState state, MinecraftPacket packet) {
        int id = protocol.getCodec().getCodec(state).getClientboundId(packet);
        LoginTest.check(id >= 0 && id < 128, "one_byte_id");
        ByteBuf bytes = Unpooled.buffer().writeByte(id);
        packet.serialize(bytes);
        return bytes;
    }

    final class Peer extends SimpleChannelInboundHandler<ByteBuf> {
        @Override public void channelActive(ChannelHandlerContext ctx) {
            accepted.complete(ctx.channel());
        }
        @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf frame) {
            ProtocolState state = acknowledgements == 0 ? LOGIN : CONFIGURATION;
            Packet packet = protocol.getCodec().getCodec(state)
                    .createServerboundPacket(protocol.getPacketHeader().readPacketId(frame), frame);
            LoginTest.check(!frame.isReadable(), "trailing_frame");
            if (packet instanceof ServerboundLoginAcknowledgedPacket) {
                acknowledgements++;
                if (compressed) ctx.channel().attr(NetworkConstants.COMPRESSION_ATTRIBUTE_KEY)
                        .set(new CompressionConfig(256, new ZlibCompression(), false));
                trace.add("peer_offer");
                sendingOpening = true;
                ctx.write(frame(new ClientboundCustomPayloadPacket(Key.key("minecraft:brand"), BRAND)));
                ctx.write(frame(new ClientboundUpdateEnabledFeaturesPacket(new Key[]{Key.key("minecraft:vanilla")})));
                ctx.writeAndFlush(frame(new ClientboundSelectKnownPacks(List.of(core)))).addListener(done -> {
                    if (!done.isSuccess()) fail(done.cause());
                    else offered.complete(null);
                });
                sendingOpening = false;
            } else if (packet instanceof ServerboundKeepAlivePacket ping) {
                LoginTest.check(ping.getPingId() == 1, "pong_value");
                pongs++;
                pong.complete(null);
            } else if (packet instanceof ServerboundSelectKnownPacks reply) {
                LoginTest.check(reply.getKnownPacks().equals(List.of(core)), "bad_pack_set");
                replies++;
                selected.complete(null);
            } else throw new AssertionError("unexpected_packet");
        }
        @Override public void exceptionCaught(ChannelHandlerContext ctx, Throwable t) { fail(t); }
    }

    void codecs(ChannelPipeline pipeline) {
        pipeline.addLast(new PacketSizerCodec(protocol.getPacketHeader()), new PacketCompressionCodec());
    }

    void wire(LocalChannel channel) {
        ChannelPipeline p = channel.pipeline();
        p.addLast(new ChannelDuplexHandler() {
            @Override public void channelRead(ChannelHandlerContext ctx, Object value) {
                if (compressed && protocol.getInboundState() == CONFIGURATION &&
                        channel.attr(NetworkConstants.COMPRESSION_ATTRIBUTE_KEY).get() == null)
                    trace.add("read_before_compression");
                ctx.fireChannelRead(value);
            }
            @Override public void flush(ChannelHandlerContext ctx) throws Exception {
                ctx.flush();
                // Test-only scheduling point. No promise or message is replaced.
                // The other LocalChannel has its own loop and never waits for this one.
                if (hold && !waited && !channel.config().isAutoRead() && protocol.getInboundState() == LOGIN) {
                    waited = true;
                    offered.get(3, TimeUnit.SECONDS);
                }
            }
        });
        codecs(p);
        p.addLast(new AutoReadFlowControlHandler(), new PacketCodec(session, true), new FlushHandler());
        p.addLast(new ChannelOutboundHandlerAdapter() {
            @Override public void read(ChannelHandlerContext ctx) {
                if (protocol.getInboundState() == CONFIGURATION && protocol.getOutboundState() == LOGIN) inlineReads++;
                ctx.read();
            }
        });
        p.addLast("manager", session);
    }

    void listen() {
        LoginTest.check(loop.inEventLoop() && session.getPacketHandlerExecutor() == player, "loop_assignment");
        session.addListener(new ClientListener(HandshakeIntent.LOGIN, false));
        session.addListener(new SessionAdapter() {
            @Override public void packetReceived(Session sender, Packet packet) {
                if (packet instanceof ClientboundCustomPayloadPacket brand) {
                    LoginTest.check(loop.inEventLoop() && brand.getChannel().equals(Key.key("minecraft:brand"))
                            && Arrays.equals(brand.getData(), BRAND), "brand_contents");
                    brands++;
                    trace.add("brand");
                }
                if (packet instanceof ClientboundUpdateEnabledFeaturesPacket) {
                    LoginTest.check(loop.inEventLoop(), "feature_thread");
                    featurePackets++;
                    trace.add("features");
                }
                if (packet instanceof ClientboundSelectKnownPacks offer) {
                    LoginTest.check(player.inEventLoop() && !loop.inEventLoop(), "player_thread");
                    offers++;
                    trace.add("known");
                    new JavaSelectKnownPacksTranslator().translate(new GeyserSession(p ->
                            loop.execute(() -> {
                                LoginTest.check(protocol.getOutboundState() == CONFIGURATION, "reply_state");
                                session.send(p);
                            })), offer);
                }
            }
            @Override public void packetSent(Session sender, Packet packet) {
                if (packet instanceof ServerboundLoginAcknowledgedPacket) {
                    ackSent++;
                    trace.add("ack_callback");
                }
            }
            @Override public void packetError(PacketErrorEvent error) {
                errors++;
                trace.add("packet_error");
                error.setSuppress(true);
            }
        });
        session.addListener(new SessionAdapter() {
            @Override public void packetError(PacketErrorEvent error) {
                if (error.shouldSuppress()) errorsObserved++;
            }
        });
        LoginTest.check(BedrockInbox.verifyLoginFirst(session, ".fixture", 42L), "guard");
        if (gated) {
            gate = new BedrockInbox(session);
            ChannelPipeline p = session.getChannel().pipeline();
            p.addBefore(p.context(session).name(), "calcite-login-read", gate);
            LoginTest.check(p.context(gate) != null && p.context(gate).executor() == loop, "gate_attachment");
        }
    }

    void login(Channel peer) {
        if (compressed) peer.write(frame(LOGIN, new ClientboundSetupCompressionPacket(256)));
        var synthetic = new GameProfile(new UUID(0, 42L), ".fixture");
        peer.writeAndFlush(frame(LOGIN, new ClientboundLoginFinishedPacket(
                synthetic, new UUID(0, 0), (byte) (compressed ? 2 : 0)))).addListener(done -> {
            if (!done.isSuccess()) fail(done.cause());
        });
    }

    boolean test(int index) throws Exception {
        LocalAddress address = new LocalAddress("login-order-" + index);
        Channel listener = new ServerBootstrap().group(peerLoop).channel(LocalServerChannel.class)
                .childHandler(new ChannelInitializer<LocalChannel>() {
                    @Override protected void initChannel(LocalChannel channel) {
                        channel.pipeline().addLast(new ChannelOutboundHandlerAdapter() {
                            @Override public void flush(ChannelHandlerContext ctx) {
                                if (sendingOpening) flushes++;
                                ctx.flush();
                            }
                        });
                        codecs(channel.pipeline());
                        channel.pipeline().addLast(new Peer());
                    }
                }).bind(address).sync().channel();
        Channel client = null, peer = null;
        try {
            client = new Bootstrap().group(loop).channel(LocalChannel.class)
                    .handler(new ChannelInitializer<LocalChannel>() {
                        @Override protected void initChannel(LocalChannel c) { wire(c); }
                    }).connect(address).sync().channel();
            peer = accepted.get(3, TimeUnit.SECONDS);
            loop.submit(this::listen).sync();
            Channel remote = peer;
            peerLoop.submit(() -> login(remote)).sync();
            offered.get(3, TimeUnit.SECONDS);
            loop.submit(() -> {}).sync();
            peer.writeAndFlush(frame(new ClientboundKeepAlivePacket(1))).sync();
            pong.get(3, TimeUnit.SECONDS);
            if (errors == 0) selected.get(3, TimeUnit.SECONDS);
            player.submit(() -> {}).sync();
            peerLoop.submit(() -> {}).sync();
            loop.submit(() -> {}).sync();
            if (failure != null) throw new AssertionError(failure);
            LoginTest.check(waited == hold && acknowledgements == 1 && ackSent == 1 && pongs == 1, "handshake");
            LoginTest.check(attempts == 1 && (gated ? inlineReads == 0 : inlineReads >= 1) && flushes == 1,
                    "read_or_flush_count");
            LoginTest.check(client.pipeline().context(BedrockInbox.class) == null && client.config().isAutoRead(),
                    "one_shot_removal");
            LoginTest.check(protocol.getInboundState() == CONFIGURATION && protocol.getOutboundState() == CONFIGURATION,
                    "state");
            boolean race = trace.contains("read_before_compression");
            LoginTest.check(!race || compressed && !gated, "unexpected_race");
            if (hold) LoginTest.check(race == (compressed && !gated), "missed_schedule");
            int n = race ? 0 : 1;
            LoginTest.check(errorsObserved == errors && errors == (race ? 3 : 0) && brands == n && featurePackets == n
                    && offers == n && replies == n,
                    "pack_count_" + trace);
            if (race) LoginTest.check(trace.lastIndexOf("packet_error") < trace.indexOf("ack_callback"), "error_order");
            if (!race) {
                LoginTest.check(trace.indexOf("brand") >= 0 && trace.indexOf("brand") < trace.indexOf("features")
                        && trace.indexOf("features") < trace.indexOf("known"),
                        "feature_order");
                if (gated) LoginTest.check(trace.indexOf("ack_callback") < trace.indexOf("brand"), "gate_order");
            }
            return race;
        } finally {
            if (client != null) client.close().sync();
            if (peer != null) peer.close().sync();
            listener.close().sync();
        }
    }

    @SuppressWarnings("deprecation") // Match the pinned bridge's Netty event loop implementation.
    public static void main(String[] args) throws Exception {
        var group = new DefaultEventLoopGroup(3);
        EventLoop client = group.next(), peer = group.next(), player = group.next();
        LoginTest.check(client != peer && player != client && player != peer, "separate_loops");
        int index = 0;
        try {
            for (boolean hold : new boolean[]{false, true})
                for (boolean compressed : new boolean[]{false, true})
                    for (boolean gated : new boolean[]{false, true})
                        new LocalOrderTest(client, peer, player, hold, compressed, gated).test(index++);
            final int pairs = 16;
            int forced = 0, ordinary = 0, gatedLoss = 0;
            for (int i = 0; i < pairs; ++i) {
                for (boolean gated : new boolean[]{(i & 1) == 0, (i & 1) != 0}) {
                    boolean idle = new LocalOrderTest(client, peer, player, false, true, gated).test(index++);
                    boolean early = new LocalOrderTest(client, peer, player, true, true, gated).test(index++);
                    if (gated && (idle || early)) gatedLoss++;
                    if (!gated && idle) ordinary++;
                    if (!gated && early) forced++;
                }
            }
            LoginTest.check(forced == pairs, "repeat_forced");
            LoginTest.check(gatedLoss == 0, "packet lost while gate enabled");
            System.out.printf("Compressed exchanges in %d pairs lost %d gated, %d forced controls, %d unforced controls%n",
                    pairs, gatedLoss, forced, ordinary);
        } finally {
            group.shutdownGracefully(0, 2, TimeUnit.SECONDS).sync();
        }
    }
}
