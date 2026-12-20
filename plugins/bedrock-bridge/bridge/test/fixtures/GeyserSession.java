package org.geysermc.geyser.session;

import java.util.function.Consumer;
import org.geysermc.mcprotocollib.network.ClientSession;
import org.geysermc.mcprotocollib.network.packet.Packet;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatAckPacket;

/** Only the Geyser endpoints used by the delivery and login tests. Never package these classes. */
public final class GeyserSession {
    private final UpstreamSession upstream = new UpstreamSession();
    private DownstreamSession downstream;
    public boolean closed;
    public int disconnects, messages, acknowledgements;
    public Runnable onMessage = () -> {};

    private final Consumer<Packet> sink;

    public GeyserSession() {
        this(packet -> { throw new AssertionError("Unexpected serverbound packet"); });
    }

    public GeyserSession(Consumer<Packet> sink) { this.sink = sink; }
    public void sendDownstreamPacket(Packet packet) { sink.accept(packet); }
    public void connect(ClientSession session) { downstream = new DownstreamSession(session); }
    public boolean isClosed() { return closed; }
    public UpstreamSession getUpstream() { return upstream; }
    public DownstreamSession getDownstream() { return downstream; }
    public void disconnect(String reason) { disconnects++; }
    public void sendDownstreamGamePacket(Packet packet) {
        if (!(packet instanceof ServerboundChatAckPacket)) throw new AssertionError("unexpected outbound packet");
        acknowledgements++;
    }
}
