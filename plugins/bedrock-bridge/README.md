# Bedrock Bridge and Bedrock Identity

## Choose a sign-in mode

Bedrock Bridge runs [Geyser](https://geysermc.org/) inside Calcite. Your players install no extra software. There is no separate proxy. [Share the player guide](docs/players.md) once you know which mode your server uses.

| Players | Install in `plugins/` | `authentication` | Profile |
| --- | --- | --- | --- |
| Bedrock players with an Xbox account | `bedrock.calcite` and `bedrock_identity.calcite` | `"xbox"` (default) | Bedrock Identity matches a verified Xbox session to one local login. |
| Players who also own Java Edition | `bedrock.calcite` only | `"java"` | Players sign in to their Java accounts through Geyser. |

Ordinary Java clients keep normal online authentication. Switching modes changes which profile the server loads. Inventories, permissions, statistics and whitelist entries can differ. There is no account linking or automatic transfer.

**Bridge 0.3.2** targets Java 26.4.1 (protocol 779) and Bedrock 26.71 (protocol 2259). Use a Calcite build containing [#1255](https://github.com/ellipog/calcite/pull/1255), merged at [`8d8a1bb5`](https://github.com/ellipog/calcite/commit/8d8a1bb50fc54ac36b9d13b7d3beebdd34a9d755). The game version alone doesn't identify the required server features. Use a 64-bit HotSpot JDK 21 on Linux or Windows x64. Linux requires file sealing and readable `/proc/self`.

## Install the two Store files

1. Stop Calcite. Back up the world, settings and plugins. Replace loose copies and older versions of these plugins. Put Bridge 0.3.2 and Identity 0.3.1 in `plugins/` and leave them packed. For Java sign-in, follow [Bridge alone](#bridge-alone) below.
2. Set `JAVA_HOME` for the server process. Both plugins run as native code with the server's permissions. Merge these settings into `calcite.properties`, retaining other plugin IDs you trust.

```properties
trusted-plugins=bedrock,bedrock_identity
require-trusted-plugins=true
local-identity-provider=bedrock_identity
velocity-forwarding=false
hot-restart=false
crash-keep-players=false
```

3. Keep `online-mode=true` and `enforce-secure-profile=true` in `server.properties`. Keep the whitelist enabled for a private server. Use different Java and Bedrock ports. Xbox sign-in needs the Java listener to accept local connections. The default blank `server-ip=` works, as do `127.0.0.1` and `0.0.0.0`. A bind to a single external or LAN address disables the local identity provider. If Java should stay private, use `127.0.0.1` and configure public Bedrock access separately.
4. **A fresh Store install accepts external Bedrock connections.** For same-computer or LAN play, create `plugins/bedrock/config.toml` **before first start** with `access = "local"` or `access = "lan"`. The [source test server](#build) starts with an explicit local setting.
5. Start Calcite. Bridge downloads [Geyser preview 398](bridge/store/SOURCES.md) from GeyserMC once (61 MiB) and verifies its SHA-256. To supply it yourself, place the verified file at `plugins/bedrock/geyser.jar` and set `download_geyser = false` and your desired `access` before startup. Authentication still requires internet access.
6. Wait for `Bridge startup completed` and check the reported access and sign-in modes. [Whitelist each guest](#whitelist-a-bedrock-player) if needed. If Java starts without Bedrock, read the first Bedrock diagnostic and the [recovery guide](bridge/README.md#limits-and-recovery). Always use a full stop and start after configuration or plugin changes.

**Windows hosting panels.** Some Windows builds wait for console input while starting the Java runtime. If startup stalls before the Bridge banner, send one blank line in the server console. For unattended hosting, test a cold start from your panel before opening the server to players.

### With Refract

[Refract](https://calcitemc.com/store/plugins/refract) lets Java players from 1.8 up join the same server. It needs no other setting, but `require-trusted-plugins=true` blocks every native plugin that isn't on the list. Without `refract` there, Calcite starts without it and older Java clients can't join. Put `refract.calcite` in `plugins/` and use this line instead:

```properties
trusted-plugins=bedrock,bedrock_identity,refract
```

Bedrock players connect as 26.4.1, so Refract leaves them alone. Java players on 1.19.2 and older can read chat, but what they write reaches nobody unless `enforce-secure-profile=false` is set in `server.properties`. Those games can't sign chat the way 26.4 asks. With `false`, the server stops requiring signed chat from everyone. Accounts are still checked and Xbox sign-in still works. Bridge alone needs the setting on `true`, so there those players can't chat.

### Bridge alone

Install only `bedrock.calcite` and trust `bedrock`. In the settings above, remove `bedrock_identity` from the trusted list and leave `local-identity-provider=` empty. Keep proxy forwarding off. Enable `enable-status=true`, online mode and secure profiles. The Java listener must accept connections at `127.0.0.1` on its configured `server-port`. Set the matching port in `plugins/bedrock/config.toml`.

```toml
access = "public"
authentication = "java"
java_port = 25565
```

Bridge checks the running Java server before accepting logins. It waits briefly for Calcite to load its profile keys and refuses a server that cannot confirm secure chat. Java mode uses Geyser's Microsoft sign-in and does not keep a list of saved logins. Use standard Java whitelisting. **Chat is read-only in Java mode** with this translator and secure profiles. Signed commands can be unavailable. Xbox mode supports ordinary labeled chat through Identity. Neither mode weakens Java signing requirements.

## Public access and domains

Give players your domain or reachable public IPv4 address and the Bedrock port, normally **19132**. The port must accept **both TCP and UDP**. TCP carries signaling and UDP carries gameplay. Check your host's port allocation, firewall and router. Bridge doesn't change these. If your provider uses shared addressing, you may need a public IPv4 allocation. See [Geyser networking](https://geysermc.org/wiki/geyser/setup/).

For a name such as `play.example.com`, point a DNS A record at the server's public IPv4 address. Players enter the name and port separately. A Java SRV record or a web-only proxy does not provide the Bedrock connection. For [HTTPS signaling](https://geysermc.org/wiki/geyser/nethernet-https/), use Geyser's `bedrock.signaling.builtin.https` settings and a certificate valid for that hostname. Protect the private key. The default listener can prompt clients to trust the server.

```toml
access = "public"
bind = "auto"
advertise = "auto"
port = 19132
```

In public mode, `bind = "auto"` listens on all IPv4 interfaces. To limit it to one interface, enter an IPv4 address assigned to the server. `advertise = "auto"` uses Geyser's external STUN discovery. It works with player-facing DNS names. To specify the advertised address instead, use a reachable IP or `advertise = "play.example.com"`. Bridge resolves up to eight usable IPv4 addresses at startup and disables STUN for this setting. Restart after a DNS change. Do not put a URL, port or public DNS name in `bind`.

On upgrade, explicit `local` and `lan` settings stay in effect. To open a formerly private instance, set `access = "public"` and remove any `CALCITE_BEDROCK_LOCAL_TEST` override. A nonempty config missing `access` defaults to local. Calcite treats a **zero-byte file** like an absent one, so write the actual key for private servers. The whitelist and bans still apply in public mode.

### Configure Bedrock

Calcite adds missing defaults while preserving the existing settings. Save each config as UTF-8, at most 16 KiB. The table covers `plugins/bedrock/config.toml`. Existing [environment overrides](bridge/README.md#install-a-verified-package) take precedence.

| Setting | Fresh default | Purpose |
| --- | --- | --- |
| `authentication` | `"xbox"` | Use the Identity pair or choose `"java"` for Bridge alone. |
| `java_port` | `25565` | Java mode only. Match the local Java listener. |
| `access` | `"public"` | External, [private LAN](#private-lan) or same-computer access. |
| `bind`, `advertise` | `"auto"` | Local IPv4 interface and public address discovery. |
| `port` | `19132` | Bedrock port for both TCP and UDP. |
| `title`, `subtitle` | `"Calcite"`, `"Bedrock Bridge"` | Server list text, up to 128 UTF-8 bytes per line. |
| `auto_register_heads` | `true` | Learn supported custom head textures for the next resource pack. |
| `welcome_menu` | `false` | Offer the Bedrock menu on join when the player is ready. |
| `lan_discovery` | `false` | Experimental LAN listing on UDP 7551. Requires LAN mode. |
| `lan_media_port` | `19133` | Separate UDP port for LAN discovery connections. |
| `java_home` | `""` | Use `JAVA_HOME` or an absolute JDK path. Use single quotes for backslashes. |
| `heap_mib` | `384` | Java heap, from 192 to 2048 MiB. Native buffers cost extra. |
| `download_geyser` | `true` | Fetch the pinned JAR once if missing. A mismatched file blocks startup. |

Bedrock and LAN listings keep your title and subtitle and show the online count and limit from Calcite's Java server list. Bridge refreshes them locally every five seconds and keeps the last valid reply if a refresh fails. With Java status disabled in Xbox mode, Bridge uses `max-players` from `server.properties` at startup and counts Bedrock connections only.

In `plugins/bedrock_identity/config.toml`, `ui_plugins` and `session_plugins` start empty. To enable the examples, use `ui_plugins = "bedrock_menu"` or `session_plugins = "bedclient"`. Both take comma-separated IDs without spaces. Check [service permissions](docs/plugin-api.md) before granting access.

## Custom heads and player settings

Leave `auto_register_heads = true` to remember supported textures when players place heads. Bridge checks the placed block again on the next tick. It also learns textures from head updates and chunks that Bedrock players receive. It does not scan unloaded worlds. A cancelled placement, a head removed before the check, a disconnect, an unsupported profile or a full queue can leave a head unregistered.

The list in `plugins/bedrock/learned-heads.txt` stores up to 256 unique texture hashes. A background worker fetches supported skins from `textures.minecraft.net` and prepares them for Geyser. A missing or incomplete learned texture is skipped at startup and retried in the background. If you stop before the download completes, the next pack can still miss it. The Bedrock resource pack is built at startup. Restart the server and accept the new pack to see the textures that were ready. Set `auto_register_heads = false` to stop collecting and ignore that file. Your manual list still works.

Geyser can download missing manual entries while starting. For a fixed catalog, edit `plugins/bedrock/custom-heads.txt` while stopped. Supply a Minecraft texture hash or a `https://textures.minecraft.net/texture/` URL per line. Use 32–64 hexadecimal characters, at most 256 entries and 64 KiB. Lines starting with `#` are comments. Avoid two different textures with the same first 32 digits. The translator uses that prefix for the asset name. See [Geyser custom skulls](https://geysermc.org/wiki/geyser/custom-skulls/).

In game, use `/geyser bridge` to see your sign-in mode, input device, ping and view distance. Available buttons include Geyser settings, quick actions and alternate attack cooldown indicators. The welcome menu skips active dialogs, forms and inventories.

For additional options, edit the generated `plugins/bedrock/config.yml` while stopped. Under `gameplay`, use `show-coordinates`, `command-suggestions`, `cooldown-type` and `emotes-enabled`. Keep `enable-custom-content` on for heads. Turning it off also stops learning and background downloads. For a server without heads, set `auto_register_heads = false` in the TOML file as well to skip placement checks. The default visible head limit is 128 within 32 blocks. Adjust `max-visible-custom-skulls` and `custom-skull-render-distance` with lower-powered clients in mind. Bridge controls authentication, transport and listeners from the TOML settings above.

## Components

| Component | Role |
| --- | --- |
| `bedrock` | Runs Geyser in an embedded JVM and manages the Bedrock listener and resource pack. |
| `bedrock_identity` | Matches the authenticated Xbox session to one local Java login, handles ordinary chat, and offers optional session and form services. |
| [`bedrock_menu`](bridge/src/bedrock_menu/README.md) | Optional native example. Use `/bedmenu` for a simple form with two tips. |
| [`bedclient`](client/README.md) | Separately built Wasm or native example. Use `/bedclient` to check your own session. |

The identity adapter covers part of what Floodgate does. It does not load Floodgate or Paper JARs, link Java accounts or upload global skins. Commands that require Java signatures and Java account-based reporting or mutes have limits. Ordinary translated chat is labeled in the viewer's language. The plugins need a full stop and restart for updates.

## Build

To package the two native Store files from source, follow [Store builds](bridge/store/README.md). The commands below build a complete server with the equivalent loose plugins.

Use an x64 Windows or Linux machine with Python 3.11+, a full HotSpot JDK 21 and the [matching Calx compiler and LLVM toolchain](https://github.com/ellipog/calx/releases/tag/v0.1.0-nightly.202612191518). This snapshot targets Java 26.4.1 (protocol 779) and Bedrock 26.71 (protocol 2259). Other versions may be incompatible.

1. Clone the entire branch. Start in its repository root.
2. Download [Geyser preview 398](https://download.geysermc.org/v2/projects/geyserpreview/versions/pr.7018/builds/398/downloads/standalone) from [Geyser PR 7018](https://github.com/GeyserMC/Geyser/pull/7018). Verify it against the [pinned SHA-256](bridge/store/SOURCES.md). A different preview build cannot be used even if it comes from the same source revision.
3. Set the shell variables below to the full paths of the Calx executable, the JDK directory and the standalone JAR. Use real paths without links. Choose a new output directory outside the checkout under an existing private parent. Build separately on each OS.

```sh
git clone --single-branch --branch rique/bedrock-bridge https://github.com/Riqqqque/calcite.git calcite-bridge
cd calcite-bridge
```

**Windows PowerShell**

```powershell
$CALX = Read-Host 'Full path to calx.exe'
$JDK = Read-Host 'Full path to JDK 21'
$GEYSER = Read-Host 'Full path to Geyser-Standalone.jar'
$OUT = Read-Host 'New server directory outside the checkout'
python -I -B plugins/bedrock-bridge/build.py --calx "$CALX" --jdk "$JDK" --geyser "$GEYSER" --output "$OUT"
if ($LASTEXITCODE) { throw 'Check the build output' }
Set-Location -LiteralPath $OUT
```

**Linux**

```sh
set -eu
: "${CALX:?Set CALX}" "${JDK:?Set JDK}" "${GEYSER:?Set GEYSER}" "${OUT:?Set OUT}"
python3 -I -B plugins/bedrock-bridge/build.py --calx "$CALX" --jdk "$JDK" --geyser "$GEYSER" --output "$OUT"
cd "$OUT"
sha256sum -c SHA256SUMS
```

The script verifies the inputs, builds the native pair, runs the [Java adapter tests](bridge/test/README.md) against the packaged classes, builds Calcite and creates a fresh server folder. `SHA256SUMS` covers the executable and plugin files. Review both editable properties files separately. For the optional form example, add `--menu` to the build command and follow the [menu setup](bridge/src/bedrock_menu/README.md). The builder does not start the server or accept any agreements.

## First start

Use a new disposable world. Only run native plugins you trust. Both plugins run with the server's privileges. Linux requires readable `/proc/self` files and sealed memory file support. See [platform requirements and recovery](bridge/README.md).

1. Read the [Minecraft EULA](https://aka.ms/MinecraftEULA). If you agree, create `eula.txt` containing `eula=true` in the new server directory. Save it as UTF-8 without a BOM.
2. The source test settings keep Java on loopback, enable online mode and require an allowlist. Leave the allowlist on during setup. For a first same-computer trial, use the local settings below. To enroll a player on a separate device, first follow the [private LAN instructions](#private-lan).
3. Use a clean process environment. Remove inherited Java option variables and extra Geyser headers as described in [setup](bridge/README.md#install-a-verified-package). Bind Bedrock to an active private IPv4 address on the host. For a server with one active private IPv4 address, the default auto-detection may be enough. Pick a free Bedrock port. The example uses 19132. The Java listener uses a different port, 25681.

**PowerShell, same computer**

Run this example in an interactive terminal. On Windows, a launcher that holds a console input pipe open can stall startup. If you installed the Store files, set `$JDK` to your JDK 21 folder first.

```powershell
$env:CALCITE_BEDROCK_JAVA_HOME = $JDK
$env:CALCITE_BEDROCK_BIND = Read-Host 'Private IPv4 address of this computer'
$env:CALCITE_BEDROCK_PORT = '19132'
$env:CALCITE_BEDROCK_LOCAL_TEST = '1'
.\calcite.exe
```

Wait for both plugins to load and for `This computer only signaling started with Xbox authentication and protocol 779`. The Java server can start before Bedrock is ready. [Join from the player client](docs/players.md), try a chat message, use the optional menu if installed, move an item and reconnect. Type `stop` at the server console and wait for a clean shutdown. Check that the same player returns with the saved inventory after another start.

## Whitelist a Bedrock player

In Java sign-in mode, use the player's Java name with `/whitelist add`. In Xbox mode, Bedrock Identity can prepare one verified entry while the whitelist stays on. The first join is still denied. Approve only someone you know. An alias typed into `/whitelist add` may be unknown before the first successful join.

1. Keep `white-list=true` and `enforce-whitelist=true`. Keep the folder private. Move any previous `plugins/bedrock_identity/whitelist-entry.json` to a secure location so it cannot be mistaken for a new result.
2. In `plugins/bedrock_identity/whitelist-request.txt`, write the player's exact Xbox gamertag on one line in UTF-8. Preserve capital letters and spaces. Enter the original gamertag even if the Java alias differs.
3. Have the player sign in through Bridge and attempt to join within 15 minutes. Look for `plugins/bedrock_identity/whitelist-entry.json`. The lookup can miss a request. If there is no fresh result, check the gamertag, folder permissions and build. Save a new request with a later modification time before retrying. Keep `whitelist-request.used` in place so an old request stays consumed.
4. Verify the mapped name and UUID with the intended player. Stop Calcite. Back up `whitelist.json` and add only the reviewed object to its existing JSON array. Preserve all other entries. Remove the temporary request and result, restart, then have the player retry.

Use one request at a time. Avoid editing it during login. Keep these files out of chat and public logs. Never ask a player for a password, token or sign-in code.

## Private LAN

Stop the server. In `plugins/bedrock/config.toml`, set `access = "lan"` and choose a private IPv4 address with `bind` or keep `bind = "auto"` if only one matches. The listener rejects public, relayed public and IPv6 peers. Private networks can span more than one subnet. Keep the port private and confirm `white-list=true` and `enforce-whitelist=true`. When you need the mapped name and UUID, [request a verified entry](#whitelist-a-bedrock-player) after the listener starts. A dot-prefixed alias alone is insufficient. Keep all entries and generated identities private. Leave `CALCITE_BEDROCK_LOCAL_TEST` **unset** for LAN play. An empty value or `0` prevents startup. Use a clean shell and the host's active private address.

```sh
: "${JDK:?Set JDK}" "${PRIVATE_IPV4:?Set the server private IPv4 address}"
unset CALCITE_BEDROCK_LOCAL_TEST
export CALCITE_BEDROCK_JAVA_HOME="$JDK" CALCITE_BEDROCK_BIND="$PRIVATE_IPV4"
export CALCITE_BEDROCK_PORT=19132
./calcite
```

On Windows, use the same PowerShell settings in a new terminal and omit the local test variable. Share the private address and port only with approved players. Back up the stopped instance before updating. Preserve the generated identity and world.

For experimental local discovery, use `lan_discovery = true`. It advertises the game on UDP 7551 and reserves a separate `lan_media_port` for connections. Use different ports and keep them on the LAN. Clients must support the signed login flow. Console menus vary. Some have no custom address field. See the [console guide](https://geysermc.org/wiki/geyser/using-geyser-with-consoles/). A local server test does not establish internet reachability or mobile and console compatibility.

## Plugin authors

Read the [service guide](docs/plugin-api.md) for session checks, forms, caller permissions, response handling and text fallbacks. [Build the optional session example separately](client/README.md#build-and-test). Keep it out of authorization decisions. A missing or denied service returns an unknown client type.

Geyser is maintained by the [GeyserMC contributors](https://github.com/GeyserMC/Geyser). Its unmodified standalone JAR is supplied separately and retains its own licenses and notices. This integration is independent of GeyserMC and the upstream Calcite project.
