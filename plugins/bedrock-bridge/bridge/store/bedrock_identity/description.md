**Keep the same Calcite profile when you reconnect from Bedrock.** Bedrock Identity binds an Xbox session verified by Geyser to one local login. Java players keep their normal online sign-in. Ordinary Bedrock chat carries a bridge label.

Install with **Bedrock Bridge 0.2.0** on one computer or a trusted LAN. The tested combination is **Minecraft for Windows 26.71** and **Java 26.4.1**. Console and mobile clients haven't been tested.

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

### Optional plugin access

In `plugins/bedrock_identity/config.toml`, `session_plugins` lets approved plugins check for a verified session. `ui_plugins` lets them show button forms and receive a choice or cancellation. Both lists start empty. Use exact plugin IDs separated by commas without spaces, then restart. Treat an unavailable session check as unknown. [Developer guide](https://github.com/Riqqqque/calcite/blob/rique/bedrock-bridge/plugins/bedrock-bridge/docs/plugin-api.md)

### Limits

Never grant access from a name prefix. Bedrock chat has no Java signature, and some signed commands are unavailable. Identity doesn't link Java accounts, upload global skins or load Floodgate or Paper plugins.

GeyserMC and its contributors develop Geyser and Floodgate. This independent MIT-licensed adapter works with the [Geyser preview](https://download.geysermc.org/v2/projects/geyserpreview/versions/pr.7018/builds/398/downloads/standalone) that Bridge downloads and verifies separately.
