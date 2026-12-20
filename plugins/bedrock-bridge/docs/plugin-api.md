# Bedrock services for Calcite plugins

These services require Bedrock Identity with Bridge in Xbox mode. They are unavailable when players use Bridge alone with Java accounts. Use your ordinary Java interface if a lookup is unavailable.

A Calcite plugin can ask whether a player joined through the Bedrock bridge and offer that player a simple menu. These experimental services require the matching patched host and bridge pair for Minecraft Java 26.4.1 (protocol 779), Bedrock 26.71 (protocol 2259) and plugin API 1.1.

| Example | Build targets | In-game behavior |
| --- | --- | --- |
| [`/bedclient`](../client/src/bedclient/bedclient.calx) | Native or Wasm | Reports a verified Bedrock session or says the client type is unknown. |
| [`/bedmenu`](../bridge/src/bedrock_menu/bedrock_menu.calx) | Native example | Offers two crafting tips. Selecting a button sends a single reply. Without a verified session the player gets a text tip. |

## What runs where

* The trusted native [`bedrock`](../bridge/src/bedrock/bedrock.toml) plugin hosts the pinned upstream Geyser preview in a shared JDK 21 JVM. Geyser translates gameplay and handles the Xbox login. No separate Velocity process is needed.
* The trusted native [`bedrock_identity`](../bridge/src/bedrock_identity/bedrock_identity.toml) plugin matches that login to a local channel and a single-use Java connection reservation. The patched host accepts a profile from its configured provider. Ordinary Java logins keep online authentication. The bridge uses Geyser's Floodgate authentication mode internally. It rejects forwarded and linked-account data.
* Consumers use Calcite services. This covers live session checks and Cumulus SimpleForm buttons. There is no drop-in Floodgate or Paper API, account linking, pre-login query, arbitrary JSON form, modal or text input here.

Neither service returns a gamertag, XUID, device data or credentials. Treat ordinary profile data as identifying. The mapped UUID has the account number in its low half. Names use a dot prefix and spaces become underscores. The fallback name encodes the account number in base 36. Never infer authentication or permissions from any of these values.

## Run either example

Install the bridge in an isolated test instance. Stop the instance before changing its plugins or settings. Keep `online-mode=true` and `enforce-secure-profile=true` in `server.properties`. Calcite must own its IPv4 Java listener directly. Disable socket handoff and set the following in `calcite.properties`.

~~~properties
local-identity-provider=bedrock_identity
velocity-forwarding=false
hot-restart=false
crash-keep-players=false
~~~

Native plugins run with server privileges. Keep existing approved entries in `trusted-plugins` and review both bridge plugins before adding them.

Copy the matching patched `plugins/sdk` to a scratch directory as `sdk`. Create a sibling folder for each example. From [bedclient](../client/src/bedclient/) or [bedrock_menu](../bridge/src/bedrock_menu/), copy only the two top-level Calx files and two TOML files. Use the host's Calx compiler. Choose one build for each example. Use `.dll` for native Windows output.

~~~sh
# In bedclient, choose Wasm or native.
calx build --target wasm32 --release --safe-only bedclient.calx -o bedclient.wasm
calx build --plugin --plugin-interrupt --release --safe-only bedclient.calx -o bedclient.so

# In bedrock_menu, build the native example.
calx build --plugin --plugin-interrupt --release --safe-only bedrock_menu.calx -o bedrock_menu.so
~~~

Stage one binary per ID beside `bedclient.toml` or `bedrock_menu.toml` in `plugins`. Both examples request `commands` and `messaging`. Select Wasm callers in `wasm-plugins` with Wasmtime available, and approved native callers in `trusted-plugins`. Set only the desired process variables before a full restart.

~~~text
CALCITE_BEDROCK_SESSION_PLUGINS=bedclient
CALCITE_BEDROCK_UI_PLUGINS=bedrock_menu
~~~

Each list accepts 1-32 distinct comma-separated IDs matching `[a-z][a-z0-9_-]{0,63}`. Missing or invalid lists disable their respective service. The host identifies the immediate caller. An approved caller can supply any live player handle. Both examples restrict the command to its sender. Avoid forwarding arbitrary requests from other plugins.

## Call the services

Request `messaging` and check `FEATURE_SERVICES` in `GlobalCtx`. Use the [session](../client/src/bedclient/bedrock_session.calx) or [UI](../bridge/src/bedrock_menu/bedrock_ui.calx) declarations to look up version 1 of the service on `bedrock_identity`. The provider uses `live:` only at export. Recording and replay disable these services. Use the current joined player's `Player.raw` including its generation.

| Service and index | Input fields | Return |
| --- | --- | --- |
| `bedrock_session` 0, `BedrockSession` | `player: u64` | Only NBT Int 1 means verified. Treat zero, Java players, errors and stale handles as unknown. |
| `bedrock_ui` 0, `BedrockFeatures` | `player: u64` | `i32` flags. Require both verified (1) and available (2) before showing. |
| `bedrock_ui` 1, `BedrockShow` | `player: u64`, `title: String`, `body: String`, `buttons: List<String>` | A positive `u64` up to `2^63 - 1` reserves a ticket. Zero means unavailable or busy. Display is asynchronous. |
| `bedrock_ui` 2, `BedrockPoll` | `player: u64`, `request: u64` | `i32` -1 pending, -2 closed or unavailable. Range-check zero-based choices. |

For exact session checks, the example matches the NBT tag directly. The SDK's general integer reader also accepts shorter numeric tags.

~~~calx
fn verified(ctx: GlobalCtx, player: Player) -> bool {
    let ok(true) = ctx.has_feature(FEATURE_SERVICES) else return false
    let ok(service) = BedrockSession.lookup(ctx, String("bedrock_identity")) else return false
    let query = BedrockSession { player: player.raw }
    // The SDK's i32 reader also accepts shorts and bytes. Require the exact wire type.
    let ok(Tag.Int(value)) = call_service(ctx, service, BedrockSession.index(), query.to_nbt()) else return false
    return value == BEDROCK_SESSION_VERIFIED
}
~~~

## Handle form replies

Use 1 to 8 buttons. Titles and labels take 1 to 64 UTF-8 bytes each. The body can be empty or contain up to 512 UTF-8 bytes. Use plain text without formatting, bidi or control characters except LF in the body. Encoded NBT arguments must fit 2,048 bytes.

Poll the same ticket under the same caller even if the availability bit clears. The example waits five ticks, then ten between attempts, up to 65 polls. It stops on the first terminal result and rechecks the player in the region handler. Only fixed tip text is sent. Recheck permissions before any privileged action.

One form may be active per session across callers. An uncommitted reservation expires after three seconds. Committed tickets and repeatable answers last 30 seconds, with at most two commits per rolling second and 64 retained results. Disconnect invalidates tickets. Ignore late replies and never reuse a ticket on reconnect.

## Optional chat relay

Outbound Bedrock chat needs both the Java relay adapter and its matching host implementation. The adapter sends plain unsigned text through the internal `calcite:local_chat_v1` channel. The host derives the sender from the verified connection, applies chat filtering and `player_chat` hooks, and adds a localized label (`[Bridge]` in English). Java viewers receive disguised chat. Commands and signed Java messages keep their ordinary paths. Plugins should use the normal chat hooks and leave the relay channel to the bridge.
