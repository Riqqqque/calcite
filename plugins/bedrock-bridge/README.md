# Bedrock Bridge and Bedrock Identity

Play on the same private Calcite world from Minecraft for Windows and Java Edition. Bedrock Bridge runs [Geyser](https://geysermc.org/) inside the server. Bedrock Identity matches a verified Xbox session to one local login. Java players keep normal online authentication. Players need no extra software. [Joining from Bedrock](docs/players.md) covers the client steps.

**Preview 0.2.0 requires the host changes in [Calcite PR #1255](https://github.com/ellipog/calcite/pull/1255).** They merged into Calcite at [`8d8a1bb5`](https://github.com/ellipog/calcite/commit/8d8a1bb50fc54ac36b9d13b7d3beebdd34a9d755). A server with the same version number but without that change cannot load this pair. Target versions are Java 26.4.1 (779) and Bedrock 26.71 (2259). Use a 64-bit HotSpot JDK 21 on Linux x64 or Windows x64. Linux also needs file sealing and readable `/proc/self`.

## Install the two Store files

1. Stop the server. Back up your world, settings and plugins. Start with a private test world. Both plugins run as native code with the server's permissions.
2. Put both `.calcite` files in the server's `plugins/` folder. Leave them packed. Remove older versions and loose copies of these two plugins first. If you already built this branch with `build.py`, it supplies loose copies. Use one installation method.
3. In `calcite.properties`, add these settings. Keep any other trusted IDs you still need. Leave Java online authentication and secure profiles enabled in `server.properties`. For private testing set the Java listener to `server-ip=127.0.0.1`. The Java port and Bedrock port must differ.

```properties
trusted-plugins=bedrock,bedrock_identity
require-trusted-plugins=true
local-identity-provider=bedrock_identity
velocity-forwarding=false
hot-restart=false
crash-keep-players=false
```

4. Set `JAVA_HOME` to your JDK 21 directory for the server process. Follow [first start](#first-start), then [whitelist a Bedrock player](#whitelist-a-bedrock-player). Bridge downloads one fixed [Geyser preview](bridge/store/SOURCES.md) from GeyserMC on first use (61 MiB) and verifies the SHA-256 before loading it. To supply it yourself, place the verified file at `plugins/bedrock/geyser.jar` and set `download_geyser = false` before startup. Xbox authentication still needs internet access.
5. Wait for `Bridge startup completed`. If Java starts without Bedrock, read the first Bedrock diagnostic in the console. Stop and start the server after changing settings. Keep the generated identity files private. See [troubleshooting](bridge/README.md#limits-and-recovery).

### Configure Bedrock

Calcite creates both config files and adds missing defaults on startup. For an existing server, change only the keys you need. Pre-create the files as UTF-8 if you need custom settings on first use. The maximum size is 16 KiB per file.

| `plugins/bedrock/config.toml` | Default | What to change |
| --- | --- | --- |
| `access` | `"local"` | Only accepts players on this computer. For [private LAN](#private-lan) use `"lan"` and a verified whitelist. |
| `bind` | `"auto"` | Selects one active private IPv4 address. Specify the address if more than one matches. The listener can be visible on the network even in local mode. |
| `port` | `19132` | The port players enter on Bedrock. |
| `title`, `subtitle` | `"Calcite"`, `"Bedrock Bridge"` | Two lines shown in the Bedrock server list. Up to 128 UTF-8 bytes each. |
| `java_home` | `""` | Uses `JAVA_HOME` when blank. Use single quotes for paths with backslashes. |
| `heap_mib` | `384` | Java heap limit from 192 to 2048 MiB. Native allocations and network buffers are additional. |
| `download_geyser` | `true` | Fetch the pinned JAR once if missing. A mismatched file blocks startup. Move it aside while stopped. |

`plugins/bedrock_identity/config.toml` leaves `ui_plugins` and `session_plugins` empty. To enable the optional examples, use `ui_plugins = "bedrock_menu"` or `session_plugins = "bedclient"`. Each is a separate list of trusted IDs, comma-separated without spaces. Check the [service permissions](docs/plugin-api.md) before granting access. Old [environment overrides](bridge/README.md#install-a-verified-package) take precedence. `CALCITE_BEDROCK_LOCAL_TEST=1` can only narrow access.

## Components

| Component | Role |
| --- | --- |
| `bedrock` | Starts Geyser and its private Bedrock listener in an embedded JVM. |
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
2. The supplied settings keep Java on loopback, enable online mode and require an allowlist. Leave the allowlist on during setup. For a first same-computer trial, use the local settings below. To enroll a player on a separate device, first follow the [private LAN instructions](#private-lan).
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

Wait for both plugins to load and for `Local signaling started with Xbox authentication and protocol 779`. The Java server can start before Bedrock is ready. [Join from the player client](docs/players.md), try a chat message, use the optional menu if installed, move an item and reconnect. Type `stop` at the server console and wait for a clean shutdown. Check that the same player returns with the saved inventory after another start.

## Whitelist a Bedrock player

Bedrock Identity can prepare one verified entry while the whitelist stays on. The first join is still denied. Approve only someone you know. An alias typed into `/whitelist add` may be unknown before the first successful join.

1. Keep `white-list=true` and `enforce-whitelist=true`. Use local mode or a trusted LAN and keep the folder private. Move any previous `plugins/bedrock_identity/whitelist-entry.json` to a secure location so it cannot be mistaken for a new result.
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

On Windows, use the same PowerShell settings in a new terminal and omit the local test variable. Share the private host address and Bedrock port only with approved players. Public hosting, port forwarding, console clients and mobile clients have not been validated. Keep the server's generated identity and world when updating. Back up the stopped instance first.

## Plugin authors

Read the [service guide](docs/plugin-api.md) for session checks, forms, caller permissions, response handling and text fallbacks. [Build the optional session example separately](client/README.md#build-and-test). Keep it out of authorization decisions. A missing or denied service returns an unknown client type.

Geyser is maintained by the [GeyserMC contributors](https://github.com/GeyserMC/Geyser). Its unmodified standalone JAR is supplied separately and retains its own licenses and notices. This integration is independent of GeyserMC and the upstream Calcite project.
