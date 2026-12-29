**Play together on one Calcite server.** Bedrock Bridge runs [Geyser](https://geysermc.org/) inside Calcite. No separate proxy or client mod is required.

- **Xbox sign-in** is the default. Add Bedrock Identity so Bedrock players can join without owning Java Edition.
- **Java sign-in** uses Bridge alone. Each player also signs in with an account that owns Java Edition.
- Use `/geyser bridge` in game for connection details and shortcuts. Bridge remembers supported custom head textures and includes them in the resource pack on the next full start. Accept the pack when joining.

### Install on Calcite

Use **Java 26.4.1** (protocol 779), a build with [#1255](https://github.com/ellipog/calcite/pull/1255), and a 64-bit HotSpot JDK 21 on Windows x64 or Linux x64. Set `JAVA_HOME` for the server. Stop Calcite and back up the world, settings and plugins. Replace older bundles and loose plugin copies. Leave the new files packed in `plugins/`. These native plugins run with the server's privileges.

Bridge 0.3.2 shows Calcite's online count and player limit in the Bedrock server list, even when the server is full. It refreshes every five seconds. With Java status disabled, it uses the configured limit at startup and counts Bedrock connections.

For Xbox sign-in, install **bedrock.calcite** 0.3.2 and keep **bedrock_identity.calcite** 0.3.1. Merge the following settings into `calcite.properties`, keeping the other plugin IDs you trust.

```properties
trusted-plugins=bedrock,bedrock_identity
require-trusted-plugins=true
local-identity-provider=bedrock_identity
velocity-forwarding=false
hot-restart=false
crash-keep-players=false
```

Keep `online-mode=true` and `enforce-secure-profile=true` in `server.properties`. Keep your whitelist on for a private server. [Enroll a Bedrock player](https://github.com/Riqqqque/calcite/tree/rique/bedrock-bridge/plugins/bedrock-bridge#whitelist-a-bedrock-player) using their verified profile. The first request stays blocked until you approve it.

### With Refract

[Refract](https://calcitemc.com/store/plugins/refract) lets Java players from 1.8 up join the same server. It needs no other setting, but `require-trusted-plugins=true` blocks every native plugin that isn't on the list. Without `refract` there, Calcite starts without it and older Java clients can't join. Put `refract.calcite` in `plugins/` and use this line instead:

```properties
trusted-plugins=bedrock,bedrock_identity,refract
```

Bedrock players connect as 26.4.1, so Refract leaves them alone. Java players on 1.19.2 and older can read chat, but what they write reaches nobody unless `enforce-secure-profile=false` is set in `server.properties`. Those games can't sign chat the way 26.4 asks. With `false`, the server stops requiring signed chat from everyone. Accounts are still checked and Xbox sign-in still works. Bridge alone needs the setting on `true`, so there those players can't chat.

### Bridge alone

Install only `bedrock.calcite`. Trust `bedrock`, leave `local-identity-provider=` empty and keep the other safeguards above. Enable `enable-status=true` and make Java reachable on the server's loopback interface. Create `plugins/bedrock/config.toml` with these settings before starting. Match `java_port` to `server-port`.

```toml
authentication = "java"
access = "public"
java_port = 25565
```

Changing sign-in modes can change inventories, permissions and whitelist entries because a Java profile and an Xbox profile have different IDs. In Java mode, chat is read-only and commands that require Java signatures are unavailable. Xbox mode relays ordinary chat with a label.

### Joining over the internet

**A fresh Store install accepts external Bedrock connections by default.** Existing local and LAN settings stay private. For upgrades, set `access = "public"` in `plugins/bedrock/config.toml` if you want internet play. Set `access = "lan"` or `"local"` before first start to restrict access. Stop and start Calcite after editing.

Give players your reachable IPv4 address or a domain with an A record and the Bedrock port, usually **19132**. The host must accept both **TCP and UDP** on that port. Bridge cannot change your firewall or router. Use a different port for Java. Wait for `Bridge startup completed`.

This preview targets Bedrock **26.71**. Use **Add Server** on compatible Windows and mobile clients. Console menus vary and may have no custom server option. LAN discovery is experimental. Mobile and console hardware remain unverified.

[Full setup and recovery](https://github.com/Riqqqque/calcite/tree/rique/bedrock-bridge/plugins/bedrock-bridge) · [Player guide](https://github.com/Riqqqque/calcite/blob/rique/bedrock-bridge/plugins/bedrock-bridge/docs/players.md)

### First connection

On first use, Bridge downloads [Geyser preview 398](https://download.geysermc.org/v2/projects/geyserpreview/versions/pr.7018/builds/398/downloads/standalone) from GeyserMC, about 61 MiB, and verifies its SHA-256. You can supply that exact JAR at `plugins/bedrock/geyser.jar` and set `download_geyser = false` in Bridge's config. Xbox sign-in still needs internet access.

GeyserMC and its contributors provide the translator. These MIT-licensed Calcite plugins are an independent integration. Geyser is a separate download.
