package org.calcite.bedrock;

import java.util.concurrent.TimeUnit;
import org.geysermc.cumulus.form.SimpleForm;
import org.geysermc.geyser.GeyserImpl;
import org.geysermc.geyser.api.event.EventRegistrar;
import org.geysermc.geyser.api.event.bedrock.SessionJoinEvent;
import org.geysermc.geyser.api.network.AuthType;
import org.geysermc.geyser.command.standalone.StandaloneCloudCommandManager;
import org.geysermc.geyser.session.GeyserSession;
import org.geysermc.geyser.util.CooldownUtils.CooldownType;
import org.geysermc.geyser.util.SettingsUtils;

/** Player-local controls. Never dispatch commands as the console or another player. */
final class BridgeMenu implements EventRegistrar {
    private final AuthType login;
    private final boolean automaticHeads;

    BridgeMenu(AuthType auth, boolean automaticHeads) {
        login = auth;
        this.automaticHeads = automaticHeads;
    }

    void install(GeyserImpl core, StandaloneCloudCommandManager commands, boolean welcome) {
        commands.command(commands.commandBuilder("geyser").literal("bridge").handler(context -> {
            var player = context.sender().connection();
            if (player != null) player.ensureInEventLoop(() -> open(player));
        }));
        if (welcome) core.eventBus().subscribe(this, SessionJoinEvent.class, event -> {
            if (event.connection() instanceof GeyserSession player)
                player.scheduleInEventLoop(() -> open(player), 2, TimeUnit.SECONDS);
        });
    }

    static boolean idle(boolean form, boolean dialog, boolean inventory, boolean closing) {
        return !(form || dialog || inventory || closing);
    }

    private static boolean available(GeyserSession player) {
        return !player.isClosed() && player.isLoggedIn() && player.isSpawned()
                && !player.getUpstream().isClosed() && player.getUpstream().isInitialized()
                && idle(player.hasFormOpen(), player.getDialogManager().open() != null,
                        player.getInventoryHolder() != null, player.isClosingInventory());
    }

    static String details(AuthType auth, String input, int ping, int client, int server, boolean automatic) {
        String latency = ping <= 0 ? "Measuring ping" : ping + " ms";
        String chunks = client > 0 && server > 0 ? "\nView distance up to " + Math.min(client, server) + " chunks" : "";
        boolean javaLogin = auth == AuthType.ONLINE;
        return (javaLogin ? "Java account" : "Xbox account") + "  ·  " + input + "  ·  " + latency + chunks +
                (javaLogin ? "\nChat is read-only. Commands that require signatures are unavailable." : "") +
                (automatic ? "\nNew heads join the pack on restart." : "") +
                "\n\nOpen again with /geyser bridge.";
    }

    private void open(GeyserSession player) {
        if (!available(player)) return;
        var builder = SimpleForm.builder().title("Bedrock Bridge")
                .content(details(login, player.inputMode().toString(), player.ping(),
                        player.getClientRenderDistance(), player.getServerRenderDistance(), automaticHeads));
        boolean settings = player.hasPermission("geyser.command.settings");
        boolean actions = player.hasPermission("geyser.command.quickactions");
        if (settings) {
            builder.button("Bedrock settings");
            builder.button("Attack cooldown on hotbar");
            builder.button("Attack cooldown at crosshair");
        }
        if (actions) builder.button("Quick actions");
        builder.button("Done");
        // GeyserSession.sendForm closes active dialogs and containers. A delayed
        // welcome must never interrupt play or replace another plugin's form.
        player.getFormCache().showForm(builder.validResultHandler(result -> {
            int index = result.clickedButtonId();
            player.executeInEventLoop(() -> {
                if (!available(player)) return;
                if (settings && index >= 0 && index < 3 && player.hasPermission("geyser.command.settings")) {
                    if (index == 0) {
                        player.getFormCache().showForm(SettingsUtils.buildForm(player));
                    } else {
                        player.getPreferencesCache().setCooldownPreference(
                                index == 1 ? CooldownType.HOTBAR : CooldownType.CROSSHAIR);
                        player.sendMessage(index == 1 ? "Attack cooldown on hotbar." : "Attack cooldown at crosshair.");
                    }
                } else if (actions && index == (settings ? 3 : 0) && player.hasPermission("geyser.command.quickactions")) {
                    player.openQuickActions();
                }
            });
        }).build());
    }
}
