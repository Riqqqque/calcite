package org.calcite.bedrock;

import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.util.BitSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.geysermc.mcprotocollib.network.event.session.PacketSendingEvent;
import org.geysermc.mcprotocollib.network.packet.Packet;
import org.geysermc.mcprotocollib.protocol.packet.common.serverbound.ServerboundCustomPayloadPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatAckPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatCommandSignedPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatPacket;

public final class RelayTest {
    private static int checks;
    private static void check(boolean yes) {
        if (!yes) throw new AssertionError("Relay check " + checks);
        checks++;
    }
    private static PacketSendingEvent run(Packet p, boolean play, boolean cancelled) {
        var event = new PacketSendingEvent(LoginTest.session(), p);
        event.setCancelled(cancelled);
        BedrockInbox.relayChat(event, play);
        return event;
    }
    private static ServerboundChatPacket text(String s) {
        return new ServerboundChatPacket(s, 7, 0, null, 0, new BitSet(), 0);
    }
    private static void pass(String s) {
        var event = run(text(s), true, false);
        check(!event.isCancelled());
        check(event.getPacket() instanceof ServerboundCustomPayloadPacket);
        ServerboundCustomPayloadPacket sent = (ServerboundCustomPayloadPacket) event.getPacket();
        var buf = Unpooled.buffer();
        try {
            sent.serialize(buf);
            var roundTrip = new ServerboundCustomPayloadPacket(buf);
            check(roundTrip.getChannel().asString().equals("calcite:local_chat_v1"));
            check(new String(roundTrip.getData(), StandardCharsets.UTF_8).equals(s));
            check(!buf.isReadable());
        } finally {
            buf.release();
        }
    }
    private static void unchanged(Packet p) {
        var event = run(p, true, false);
        check(!event.isCancelled() && event.getPacket() == p);
    }
    private static void lifetime(int order) {
        var client = new EmbeddedChannel();
        var backend = new EmbeddedChannel();
        var retired = new AtomicInteger();
        if (order == 2) client.close().syncUninterruptibly();
        if (order == 3) backend.close().syncUninterruptibly();
        Identity.releaseOnClose(client, backend, retired::incrementAndGet);
        check(retired.get() == (order >= 2 ? 1 : 0));
        if ((order & 1) == 0) client.close().syncUninterruptibly();
        else backend.close().syncUninterruptibly();
        check(retired.get() == 1);
        var replacement = new EmbeddedChannel();
        var next = new EmbeddedChannel();
        var own = new AtomicInteger();
        Identity.releaseOnClose(replacement, next, own::incrementAndGet);
        backend.finishAndReleaseAll();
        client.finishAndReleaseAll();
        check(retired.get() == 1 && own.get() == 0);
        next.finishAndReleaseAll();
        replacement.finishAndReleaseAll();
        check(own.get() == 1);
    }
    private static void queued() {
        var client = new EmbeddedChannel();
        var next = new EmbeddedChannel();
        check(BedrockInbox.current(client) == null);
        BedrockInbox.beginPlay(client);
        var before = BedrockInbox.current(client);
        check(before != null);
        BedrockInbox.beginPlay(client);
        var receipts = BedrockInbox.current(client);
        check(receipts != null && before != receipts);
        var acks = new AtomicInteger();
        client.eventLoop().execute(() -> {
            if (BedrockInbox.current(client) == receipts) acks.incrementAndGet();
        });
        BedrockInbox.retire(client);
        check(client.isActive() && BedrockInbox.retired(client));
        check(BedrockInbox.current(client) == null);
        BedrockInbox.beginPlay(client);
        BedrockInbox.beginPlay(next);
        client.runPendingTasks();
        check(acks.get() == 0 && BedrockInbox.current(client) == null);
        check(!BedrockInbox.retired(next) && BedrockInbox.current(next) != null);
        client.finishAndReleaseAll();
        next.finishAndReleaseAll();
    }
    public static void main(String[] args) {
        queued();
        for (String s : List.of("hello", "  hello  ", "猫🐟", "🧱".repeat(128), "界".repeat(256),
                "@a", "<moderator> hello", "{\"text\":\"test\"}", "hi /tell", "\\u00a7")) pass(s);
        for (String s : List.of("", " ", "/say test", "   /op me", "§c", "x\ny", "x\ty", "a\u007fb",
                "x\ud800y", "x\udc00", "a".repeat(257), "🧱".repeat(128) + "x")) {
            check(run(text(s), true, false).isCancelled());
        }
        check(run(text("a"), false, false).isCancelled());
        var cancelled = text("cancelled");
        var denied = run(cancelled, true, true);
        check(denied.isCancelled() && denied.getPacket() == cancelled);
        unchanged(new ServerboundChatPacket("signed", 7, 0, new byte[256], 0, new BitSet(), 0));
        unchanged(new ServerboundChatPacket("offset", 7, 0, null, 1, new BitSet(), 0));
        unchanged(new ServerboundChatPacket("checksum", 7, 0, null, 0, new BitSet(), 1));
        unchanged(new ServerboundChatPacket("salt", 7, 1, null, 0, new BitSet(), 0));
        unchanged(new ServerboundChatPacket("seen", 7, 0, null, 0, BitSet.valueOf(new long[]{2}), 0));
        unchanged(new ServerboundChatAckPacket(1));
        unchanged(new ServerboundChatCommandSignedPacket("msg demo hi", 7, 0, List.of(), 0, new BitSet(), (byte)0));
        for (int i = 0; i < 4; i++) lifetime(i);
        System.out.println("Relay and exact session cleanup passed " + checks + " checks");
    }
}
