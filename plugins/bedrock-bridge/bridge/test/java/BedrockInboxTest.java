package org.calcite.bedrock;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.util.internal.logging.InternalLoggerFactory;
import io.netty.util.internal.logging.JdkLoggerFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import net.kyori.adventure.text.Component;
import org.geysermc.mcprotocollib.network.event.session.PacketSendingEvent;
import org.geysermc.mcprotocollib.network.packet.PacketRegistry;
import org.geysermc.mcprotocollib.protocol.codec.MinecraftTypes;
import org.geysermc.mcprotocollib.protocol.data.game.chat.ChatFilterType;
import org.geysermc.mcprotocollib.protocol.data.game.entity.player.HandPreference;
import org.geysermc.mcprotocollib.protocol.data.game.setting.ChatVisibility;
import org.geysermc.mcprotocollib.protocol.data.game.setting.ParticleStatus;
import org.geysermc.mcprotocollib.protocol.data.game.setting.SkinPart;
import org.geysermc.mcprotocollib.protocol.packet.common.serverbound.ServerboundClientInformationPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundPlayerChatPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatAckPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundClientTickEndPacket;

/** Offline packet and receipt checks. There is no Geyser instance or live connection. */
public final class BedrockInboxTest {
    private static final int FIXTURE_ID = 5;
    private static final String CONTENT = "😀 B4́D";
    private static final UUID SENDER = new UUID(1, 2);

    private static void check(boolean ok, String failure) {
        if (!ok) throw new AssertionError(failure);
    }

    private static void rejects(Runnable action) {
        try {
            action.run();
            throw new AssertionError("accepted an invalid frame or receipt");
        } catch (RuntimeException expected) {
            // The adapter must reject the input without acknowledging it.
        }
    }

    // Use the protocol's real fields and registry, never sign a packet.
    private static ByteBuf wire(int kind, byte[] mask, boolean decoration) {
        ByteBuf body = Unpooled.buffer();
        MinecraftTypes.writeVarInt(body, 0);
        MinecraftTypes.writeUUID(body, SENDER);
        MinecraftTypes.writeVarInt(body, 9);
        body.writeBoolean(false);
        MinecraftTypes.writeString(body, CONTENT);
        body.writeLong(123).writeLong(0);
        MinecraftTypes.writeVarInt(body, 0);
        body.writeBoolean(decoration);
        if (decoration) MinecraftTypes.writeComponent(body, Component.text("unfiltered decoration"));
        MinecraftTypes.writeVarInt(body, kind);
        if (mask != null) {
            MinecraftTypes.writeVarInt(body, mask.length);
            body.writeBytes(mask);
        }
        MinecraftTypes.writeVarInt(body, 1); // bound chat type 0
        MinecraftTypes.writeComponent(body, Component.text("Tester"));
        body.writeBoolean(false);
        return body;
    }

    private static BedrockInbox.Received read(PacketRegistry registry, ByteBuf in) {
        try {
            var result = (BedrockInbox.Received) registry.createClientboundPacket(FIXTURE_ID, in);
            check(!in.isReadable(), "leftover bytes");
            return result;
        } finally {
            in.release();
        }
    }

    private static void settings() {
        var original = new ServerboundClientInformationPacket("en_us", 7, ChatVisibility.HIDDEN,
            false, List.of(SkinPart.CAPE), HandPreference.LEFT_HAND, false, false, ParticleStatus.MINIMAL);
        var event = new PacketSendingEvent(null, original);
        BedrockInbox.requestFiltering(event);
        var filtered = (ServerboundClientInformationPacket) event.getPacket();
        check(filtered.isTextFilteringEnabled() && !original.isTextFilteringEnabled() &&
            original.equals(filtered.withTextFilteringEnabled(false)), "changed unrelated settings or shared state");
        BedrockInbox.requestFiltering(event);
        check(event.getPacket() == filtered && !event.isCancelled(), "unnecessary setting change");
        var cancelled = new PacketSendingEvent(null, original);
        cancelled.setCancelled(true);
        BedrockInbox.requestFiltering(cancelled);
        check(cancelled.isCancelled() && cancelled.getPacket() == original, "overrode a cancellation");
        var other = ServerboundClientTickEndPacket.INSTANCE;
        var untouched = new PacketSendingEvent(null, other);
        BedrockInbox.requestFiltering(untouched);
        check(untouched.getPacket() == other && !untouched.isCancelled(), "changed another packet type");
    }

    private static void framing() {
        PacketRegistry registry = new PacketRegistry();
        registry.registerClientbound(FIXTURE_ID, ClientboundPlayerChatPacket.class, new BedrockInbox.Reader());
        var plain = read(registry, wire(0, null, false));
        check(plain.visible.equals(Component.text(CONTENT)), "pass through");
        var decorated = read(registry, wire(0, null, true));
        check(decorated.visible.equals(Component.text("unfiltered decoration")), "decoration lost");
        var none = read(registry, wire(1, null, true));
        check(none.visible == null, "fully filtered text disclosed");
        var partial = read(registry, wire(2, new byte[]{120}, true));
        ByteBuf envelope = Unpooled.buffer().writeZero(9);
        ByteBuf source = wire(2, new byte[]{120}, true);
        try {
            envelope.writeBytes(source).writeZero(2);
            ByteBuf slice = envelope.retainedSlice(7, envelope.readableBytes() - 9).skipBytes(2);
            check(read(registry, slice).visible.equals(partial.visible), "nonzero packet offset");
        } finally {
            source.release();
            envelope.release();
        }
        check(partial.getFilterMask() == ChatFilterType.PARTIALLY_FILTERED, "partial kind");
        check(partial.getContent().equals(CONTENT) && partial.getUnsignedContent().equals(decorated.visible),
            "original fields changed");
        check(partial.visible.equals(Component.text("😀 ####")), "masked text or decoration leaked");
        check(partial.getMessageSignature() == null && partial.getGlobalIndex() == 0 &&
            partial.getSender().equals(SENDER) && partial.getIndex() == 9 && partial.getTimeStamp() == 123 &&
            partial.getName().equals(Component.text("Tester")) && partial.getTargetName() == null,
            "packet boundaries changed");
        check(BedrockInbox.masked("abcdefghij", new byte[]{-128, 1}).equals("abcdefg##j"), "byte boundary");
        check(BedrockInbox.masked("😀", new byte[]{3}).equals("##"), "paired surrogate");
        check(BedrockInbox.masked("😀", new byte[]{1}).equals("#\ufffd"), "split leading surrogate");
        check(BedrockInbox.masked("😀", new byte[]{2}).equals("\ufffd#"), "split trailing surrogate");
        check(BedrockInbox.masked("A".repeat(256), new byte[32]).length() == 256, "limit");
        rejects(() -> read(registry, wire(2, new byte[]{-128}, false)));
        rejects(() -> read(registry, wire(2, new byte[33], false)));
        rejects(() -> read(registry, wire(3, null, false)));
        rejects(() -> read(registry, wire(0, null, false).writeByte(0)));
        rejects(() -> read(registry, wire(2, null, true)));
        ByteBuf all = wire(2, new byte[]{120}, true);
        try {
            for (int split = 0; split < all.readableBytes(); ++split) {
                ByteBuf cut = all.retainedSlice(0, split);
                rejects(() -> read(registry, cut));
            }
        } finally {
            all.release();
        }
    }

    private static void receipts() {
        // These two-byte counters exercise equality and ordering only.
        // They never appear in a message, a wire frame or a signing API.
        var state = new BedrockInbox.Receipts();
        List<Integer> callbacks = new ArrayList<>();
        int[] delivered = {0};
        Consumer<ServerboundChatAckPacket> ack = packet -> {
            check(packet.getOffset() == 1, "offset does not match one consumed item");
            check(callbacks.size() < delivered[0], "receipt before delivery");
            callbacks.add(packet.getOffset());
        };
        Runnable delivery = () -> ++delivered[0];
        for (int i = 0; i < 4100; ++i) {
            state.accept(i, new byte[]{(byte)(i >>> 8), (byte)i}, delivery, ack);
            check(callbacks.size() == i + 1, "lost receipt");
        }
        byte[] repeat = {16, 3};
        state.accept(4100, repeat, delivery, ack);
        state.accept(4101, null, delivery, ack);
        state.accept(4102, repeat.clone(), delivery, ack);
        state.accept(4103, null, null, ack);
        check(callbacks.size() == 4100, "duplicate, unsigned or hidden receipt");
        state.accept(4104, new byte[]{1}, delivery, ack);
        state.accept(4105, repeat, delivery, ack);
        check(callbacks.size() == 4102, "nonadjacent token");
        rejects(() -> state.accept(4106, new byte[]{6}, () -> { throw new IllegalStateException(); }, ack));
        rejects(() -> state.accept(4107, new byte[]{7}, delivery, ack));
        check(callbacks.size() == 4102, "acknowledged after failed delivery");
        var gap = new BedrockInbox.Receipts();
        rejects(() -> gap.accept(1, new byte[]{1}, delivery, ack));
        rejects(() -> gap.accept(0, new byte[]{1}, delivery, ack));
        var hidden = new BedrockInbox.Receipts();
        rejects(() -> hidden.accept(0, new byte[]{1}, null, ack));
        check(callbacks.size() == 4102, "acknowledged unconsumed item");
        var restarted = new BedrockInbox.Receipts();
        restarted.accept(0, repeat, delivery, ack);
        check(callbacks.size() == 4103, "new session shared old deduplication state");
        var disconnected = new BedrockInbox.Receipts();
        rejects(() -> disconnected.accept(0, new byte[]{1}, delivery,
            packet -> { throw new IllegalStateException(); }));
        rejects(() -> disconnected.accept(1, new byte[]{2}, delivery, ack));
        check(callbacks.size() == 4103, "receipt after transport failure");
    }

    public static void main(String[] args) {
        InternalLoggerFactory.setDefaultFactory(JdkLoggerFactory.INSTANCE);
        settings();
        framing();
        receipts();
        System.out.println("Inbox passed settings, masks, truncation, 4,100 deliveries, duplicates, failure and reset");
    }
}
