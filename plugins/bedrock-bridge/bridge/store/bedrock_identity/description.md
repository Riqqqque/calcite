**Keep the same Calcite profile when you reconnect from Bedrock.** Bedrock Identity binds an Xbox session verified by Geyser to one local login. Java players keep their normal online sign-in. Ordinary Bedrock chat carries a bridge label.

Players need a signed-in Bedrock account. Java Edition ownership is optional with this pair. Bedrock Bridge handles connections, downloads [Geyser preview 398](https://download.geysermc.org/v2/projects/geyserpreview/versions/pr.7018/builds/398/downloads/standalone) and checks its SHA-256. Identity works only with Bridge in Xbox mode.

### Install on Calcite

Use **Java 26.4.1** (protocol 779), a build with [#1255](https://github.com/ellipog/calcite/pull/1255), and a 64-bit HotSpot JDK 21 on Windows x64 or Linux x64. Set `JAVA_HOME` for the server. Stop Calcite and back up the world, settings and plugins. Replace older bundles and loose plugin copies. Leave the new files packed in `plugins/`. These native plugins run with the server's privileges.

For Xbox sign-in, install **bedrock.calcite** and **bedrock_identity.calcite** together at version 0.3.1. Merge the following settings into `calcite.properties`, keeping the other plugin IDs you trust.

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

Bedrock players connect as 26.4.1, so Refract leaves them alone. Java players on 1.19.2 and older can read chat, but what they write reaches nobody unless `enforce-secure-profile=false` is set in `server.properties`. Those games can't sign chat the way 26.4 asks. With `false`, the server stops requiring signed chat from everyone. Accounts are still checked and Xbox sign-in still works.

### Joining over the internet

**A fresh Store install accepts external Bedrock connections by default.** Existing local and LAN settings stay private. For upgrades, set `access = "public"` in `plugins/bedrock/config.toml` if you want internet play. Set `access = "lan"` or `"local"` before first start to restrict access. Stop and start Calcite after editing.

Give players your reachable IPv4 address or a domain with an A record and the Bedrock port, usually **19132**. The host must accept both **TCP and UDP** on that port. Bridge cannot change your firewall or router. Use a different port for Java. Wait for `Bridge startup completed`.

This preview targets Bedrock **26.71**. Use **Add Server** on compatible Windows and mobile clients. Console menus vary and may have no custom server option. LAN discovery is experimental. Mobile and console hardware remain unverified.

[Full setup and recovery](https://github.com/Riqqqque/calcite/tree/rique/bedrock-bridge/plugins/bedrock-bridge) · [Player guide](https://github.com/Riqqqque/calcite/blob/rique/bedrock-bridge/plugins/bedrock-bridge/docs/players.md)

### Optional plugin access

In `plugins/bedrock_identity/config.toml`, `session_plugins` lets approved plugins check for a verified session. `ui_plugins` lets them show button forms and receive a choice or cancellation. Both lists start empty. Use exact plugin IDs separated by commas without spaces, then restart. Treat an unavailable session check as unknown. [Developer guide](https://github.com/Riqqqque/calcite/blob/rique/bedrock-bridge/plugins/bedrock-bridge/docs/plugin-api.md)

### Limits

Never grant access from a name prefix. Bedrock chat has no Java signature, and some signed commands are unavailable. Identity doesn't link Java accounts, upload global skins or load Floodgate or Paper plugins.

GeyserMC and its contributors develop Geyser and Floodgate. This independent MIT-licensed adapter works with the [Geyser preview](https://download.geysermc.org/v2/projects/geyserpreview/versions/pr.7018/builds/398/downloads/standalone) that Bridge downloads and verifies separately.
