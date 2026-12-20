package org.geysermc.geyser.session;

import org.geysermc.mcprotocollib.network.ClientSession;

public record DownstreamSession(ClientSession session) {
    public ClientSession getSession() { return session; }
}
