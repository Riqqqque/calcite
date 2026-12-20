package org.calcite.bedrock;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.concurrent.EventExecutor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import org.geysermc.mcprotocollib.auth.GameProfile;
import org.geysermc.mcprotocollib.network.event.session.PacketSendingEvent;
import org.geysermc.mcprotocollib.network.event.session.SessionAdapter;
import org.geysermc.mcprotocollib.network.session.NetworkSession;
import org.geysermc.mcprotocollib.protocol.ClientListener;
import org.geysermc.mcprotocollib.protocol.MinecraftProtocol;
import org.geysermc.mcprotocollib.protocol.data.handshake.HandshakeIntent;
import org.geysermc.mcprotocollib.protocol.packet.login.clientbound.ClientboundLoginFinishedPacket;
import org.geysermc.mcprotocollib.protocol.packet.login.serverbound.ServerboundLoginAcknowledgedPacket;
import static org.geysermc.mcprotocollib.protocol.data.ProtocolState.*;

/** Verify the login gate before running the two-sided configuration exchange. */
public final class LoginTest {
    static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    static final class Counter extends ChannelOutboundHandlerAdapter {
        int reads, flushes;
        @Override public void read(ChannelHandlerContext ctx) { ++reads; }
        @Override public void flush(ChannelHandlerContext ctx) { ++flushes; ctx.flush(); }
    }

    enum End { COMPLETE, PAUSE, CLOSE, REMOVE, STUCK, STUCK_PAUSED, REJECTED, MANUAL }

    static NetworkSession session() {
        var protocol = new MinecraftProtocol();
        protocol.setUseDefaultListeners(false);
        protocol.setInboundState(LOGIN);
        protocol.setOutboundState(LOGIN);
        return new NetworkSession(null, protocol, Runnable::run) {};
    }

    static ChannelHandlerContext rejecting(ChannelHandlerContext ctx) {
        var loader = LoginTest.class.getClassLoader();
        var rejected = Proxy.newProxyInstance(loader, new Class<?>[] {EventExecutor.class},
                (proxy, method, args) -> {
                    check(method.getName().equals("execute"), "executor_method");
                    throw new RejectedExecutionException("fixture_shutdown");
                });
        return (ChannelHandlerContext) Proxy.newProxyInstance(loader, new Class<?>[] {ChannelHandlerContext.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("executor")) return rejected;
                    try {
                        return method.invoke(ctx, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    static void lifecycle(End end) {
        var session = session();
        var protocol = session.getPacketProtocol();
        var gate = new BedrockInbox(session);
        var counter = new Counter();
        var channel = new EmbeddedChannel(counter, gate);
        var ctx = channel.pipeline().context(gate);
        try {
            counter.reads = 0;
            gate.read(ctx);
            check(counter.reads == 1, "ordinary_read");
            protocol.setInboundState(CONFIGURATION);
            if (end == End.REJECTED) {
                gate.read(rejecting(ctx));
                channel.runPendingTasks();
                check(!channel.isActive() && counter.reads == 1, "rejected_executor");
                return;
            }
            if (end == End.MANUAL) {
                channel.config().setAutoRead(false);
                gate.read(ctx);
                channel.runPendingTasks();
                check(channel.isActive() && counter.reads == 2, "manual_read");
                return;
            }
            gate.read(ctx);
            gate.read(ctx);
            check(counter.reads == 1 && channel.pipeline().context(gate) != null, "defer");
            boolean stuck = end == End.STUCK || end == End.STUCK_PAUSED;
            if (!stuck) protocol.setOutboundState(CONFIGURATION);
            if (end == End.PAUSE || end == End.STUCK_PAUSED) channel.config().setAutoRead(false);
            if (end == End.REMOVE) channel.pipeline().remove(gate);
            if (end == End.CLOSE) ctx.close();
            channel.runPendingTasks();
            boolean closed = end == End.CLOSE || stuck;
            check(channel.isActive() != closed, "active_" + end);
            check(counter.reads == (closed || end == End.PAUSE ? 1 : 2), "resume_" + end);
            if (!closed) check(channel.pipeline().context(gate) == null, "gate_removed");
            if (end == End.PAUSE) {
                channel.config().setAutoRead(true);
                check(counter.reads == 2, "resume_after_pause");
            }
            if (end == End.COMPLETE) {
                ByteBuf value = Unpooled.buffer(1).writeByte(99);
                channel.writeOutbound(value);
                ByteBuf result = channel.readOutbound();
                check(value == result && result.refCnt() == 1 && result.readByte() == 99, "buffer_owner");
                check(result.release() && channel.readOutbound() == null && counter.flushes == 1, "one_flush");
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    enum Reject { MISSING, NAME, NUMBER, PREMATURE, DUPLICATE, DISPLACED }

    static void authentication(Reject why) {
        var session = session();
        var stock = new ClientListener(HandshakeIntent.LOGIN, false);
        if (why == Reject.DISPLACED) session.addListener(new SessionAdapter());
        session.addListener(stock);
        boolean attached = BedrockInbox.verifyLoginFirst(session, ".fixture", 42L);
        if (why == Reject.DISPLACED) {
            check(!attached, "wrong_listener_order");
            return;
        }
        var guard = session.getListeners().getFirst();
        check(attached && session.getListeners().get(1) == stock, "guard_order");
        if (why != Reject.PREMATURE) {
            var profile = new GameProfile(new UUID(0, why == Reject.NUMBER ? 43L : 42L),
                    why == Reject.NAME ? ".different" : ".fixture");
            var packet = new ClientboundLoginFinishedPacket(why == Reject.MISSING ? null : profile,
                    new UUID(0, 0), (byte) 0);
            if (why == Reject.DUPLICATE) guard.packetReceived(session, packet);
            try {
                guard.packetReceived(session, packet);
                throw new AssertionError("accepted_" + why);
            } catch (IllegalStateException expected) {
                // A failed or repeated validation must block any later acknowledgement.
            }
        }
        var event = new PacketSendingEvent(session, new ServerboundLoginAcknowledgedPacket());
        try {
            guard.packetSending(event);
            throw new AssertionError("uncancelled_" + why);
        } catch (IllegalStateException expected) {
            check(event.isCancelled(), "cancelled");
        }
    }

    static void rejectThroughSession(boolean mismatchName) {
        var session = session();
        var channel = new EmbeddedChannel(new BedrockInbox(session), session);
        try {
            session.addListener(new ClientListener(HandshakeIntent.LOGIN, false));
            check(BedrockInbox.verifyLoginFirst(session, ".fixture", 42L), "listener_reorder");
            var wrong = new GameProfile(new UUID(0, mismatchName ? 42L : 43L),
                    mismatchName ? ".different" : ".fixture");
            channel.writeInbound(new ClientboundLoginFinishedPacket(wrong, new UUID(0, 0), (byte) 0));
            channel.runPendingTasks();
            check(!channel.isActive() && channel.outboundMessages().isEmpty(), "reject_without_ack");
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    public static void main(String[] args) throws Exception {
        check(!BedrockInbox.ready(), "unexpected translator registration");
        for (End end : End.values()) lifecycle(end);
        for (Reject why : Reject.values()) authentication(why);
        rejectThroughSession(true);
        rejectThroughSession(false);
        System.out.println("Login passed 8 lifecycle, 6 guard and 2 session rejection cases");
        LocalOrderTest.main(args);
        check(!BedrockInbox.ready(), "translator registration changed");
    }
}
