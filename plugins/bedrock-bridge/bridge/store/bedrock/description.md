**Join a private Calcite world from Minecraft for Windows.** Bedrock Bridge runs [Geyser](https://geysermc.org/) inside Calcite. Bedrock Identity handles sign-in. Players need an Xbox sign-in and the server's Bedrock address and port. They don't need a Java account, a client mod or a separate proxy.

The tested combination is **Bedrock 26.71** and **Java 26.4.1**. This preview is for one computer or a trusted LAN. Console and mobile clients haven't been tested.

### Install both plugins

Use Calcite with [#1255](https://github.com/ellipog/calcite/pull/1255) merged at `8d8a1bb5`, a 64-bit HotSpot JDK 21 and an x64 Windows or Linux host. A matching Minecraft version alone doesn't guarantee the server includes the change.

1. Stop Calcite and back up the world, settings and plugins. Move older copies of this pair out of `plugins/`. Place `bedrock.calcite` and `bedrock_identity.calcite` there, both at 0.2.0. Leave them packed.
2. Set `JAVA_HOME` for the server process. In `calcite.properties`, merge these settings with the trusted IDs you already use. Both native plugins run with the server's permissions.

```properties
trusted-plugins=bedrock,bedrock_identity
require-trusted-plugins=true
local-identity-provider=bedrock_identity
velocity-forwarding=false
hot-restart=false
crash-keep-players=false
```

3. In `server.properties`, use `server-ip=127.0.0.1` to keep Java on this computer. Keep `online-mode=true`, `enforce-secure-profile=true`, `white-list=true` and `enforce-whitelist=true`. Use different ports for Java and Bedrock.
4. Start Calcite and wait for `Bridge startup completed`. By default only players on the server computer can join through Bridge, though the listener uses a private IPv4 address.
5. For LAN play, stop Calcite, set `access = "lan"` in `plugins/bedrock/config.toml` and restart. Set `bind` to the private IPv4 address if more than one matches. Keep the whitelist on and the port private. Use [the verified profile lookup](https://github.com/Riqqqque/calcite/tree/rique/bedrock-bridge/plugins/bedrock-bridge#whitelist-a-bedrock-player) to enroll each player. The first attempt stays blocked until you approve it.

[Setup and recovery](https://github.com/Riqqqque/calcite/tree/rique/bedrock-bridge/plugins/bedrock-bridge) · [How players join](https://github.com/Riqqqque/calcite/blob/rique/bedrock-bridge/plugins/bedrock-bridge/docs/players.md)

### First connection

On first use, Bridge downloads [Geyser preview 398](https://download.geysermc.org/v2/projects/geyserpreview/versions/pr.7018/builds/398/downloads/standalone) from GeyserMC, about 61 MiB, and verifies its SHA-256. You can supply that exact JAR at `plugins/bedrock/geyser.jar` and set `download_geyser = false` in Bridge's config. Xbox sign-in still needs internet access.

In Minecraft for Windows, choose **Play → Servers → Add Server**. Use the server's private IPv4 address and Bedrock port, **19132** by default. Send a message and reconnect to check your profile.

GeyserMC and its contributors provide the translator. These MIT-licensed Calcite plugins are an independent integration. Geyser is a separate download.
