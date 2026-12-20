package org.geysermc.geyser.translator.text;

import java.util.UUID;
import net.kyori.adventure.text.Component;
import org.geysermc.geyser.session.GeyserSession;
import org.geysermc.mcprotocollib.protocol.data.game.Holder;
import org.geysermc.mcprotocollib.protocol.data.game.chat.ChatType;

public final class MessageTranslator {
    public static void handleChatPacket(GeyserSession player, Component text, Holder<ChatType> type,
                                        Component target, Component name, UUID sender) {
        if (!text.equals(Component.text(player.expectedText))) throw new AssertionError("unexpected chat text");
        player.messages++;
        player.onMessage.run();
    }
}
