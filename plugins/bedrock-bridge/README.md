# Bedrock bridge for Calcite

This branch lets a signed-in Bedrock player join a private Calcite server. It embeds [Geyser](https://github.com/GeyserMC/Geyser) in a native plugin. A second plugin verifies the translated player's identity. Both run in the same server process. Java players keep normal online authentication. No Velocity server is required.

**Experimental source build.** The server and its SDK on this branch include the [local identity API](../../docs/plugins/providers.md#authentication). Use them together. This directory contains source and tests. You'll need the external compiler, JDK and Geyser preview below. If someone else is hosting, skip to [joining as a player](docs/players.md).

| Component | Role |
| --- | --- |
| `bedrock` | Starts Geyser and its private Bedrock listener in an embedded JVM. |
| `bedrock_identity` | Matches the authenticated Xbox session to one local Java login, handles ordinary chat, and offers optional session and form services. |
| [`bedrock_menu`](bridge/src/bedrock_menu/README.md) | Optional native example. Use `/bedmenu` for a simple form with two tips. |
| [`bedclient`](client/README.md) | Separately built Wasm or native example. Use `/bedclient` to check your own session. |

The identity adapter covers part of what Floodgate does. It does not load Floodgate or Paper JARs, link Java accounts or upload global skins. Commands that require Java signatures and Java account-based reporting or mutes have limits. Ordinary translated chat is labeled in the viewer's language. The plugins need a full stop and restart for updates.

## Build

Use an x64 Windows or Linux machine with Python 3.11+, a full HotSpot JDK 21 and the [matching Calx compiler and LLVM toolchain](https://github.com/ellipog/calx/releases/tag/v0.1.0-nightly.202612191518). This snapshot targets Java 26.4.1 (protocol 779) and Bedrock 26.71 (protocol 2259). Other versions may be incompatible.

1. Clone the entire branch. Start in its repository root.
2. Obtain the [Geyser preview artifact](https://github.com/GeyserMC/Geyser/actions/runs/50278213071/artifacts/17217743620) from [Geyser PR 7018](https://github.com/GeyserMC/Geyser/pull/7018). GitHub may require sign-in. Compare the archive and extracted standalone JAR to the [pinned SHA-256 values](bridge/README.md#build-from-source). Actions downloads expire. If the exact artifact is unavailable, this build requires a trusted copy matching that JAR hash.
3. Set the shell variables below to the full paths of the Calx executable, the JDK directory and the extracted standalone JAR. Use real paths without links. Choose a new output directory outside the checkout under an existing private parent. Build separately on each OS.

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
python -I -B plugins/bedrock-bridge/build.py --calx "$CALX" --jdk "$JDK" --geyser "$GEYSER" --output "$OUT" --menu
if ($LASTEXITCODE) { throw 'Check the build output' }
Set-Location -LiteralPath $OUT
```

**Linux**

```sh
set -eu
: "${CALX:?Set CALX}" "${JDK:?Set JDK}" "${GEYSER:?Set GEYSER}" "${OUT:?Set OUT}"
python3 -I -B plugins/bedrock-bridge/build.py --calx "$CALX" --jdk "$JDK" --geyser "$GEYSER" --output "$OUT" --menu
cd "$OUT"
sha256sum -c SHA256SUMS
```

The script verifies the inputs, builds the native pair, runs the [Java adapter tests](bridge/test/README.md) against the packaged classes, builds Calcite and creates a fresh server folder. `SHA256SUMS` covers the executable and plugin files. Review both editable properties files separately. Omit `--menu` and the UI variable below if you only want the bridge. The builder does not start the server or accept any agreements.

## First start

Use a new disposable world. Only run native plugins you trust. Both plugins run with the server's privileges. Linux requires readable `/proc/self` files and sealed memory file support. See [platform requirements and recovery](bridge/README.md).

1. Read the [Minecraft EULA](https://aka.ms/MinecraftEULA). If you agree, create `eula.txt` containing `eula=true` in the new server directory. Save it as UTF-8 without a BOM.
2. The supplied settings keep Java on loopback, enable online mode and require an allowlist. For a first **same-computer** trial on a fresh server with no existing players, first set `CALCITE_BEDROCK_LOCAL_TEST=1` as below. If you have no verified entry yet, set `white-list=false` only in this disposable local setup. Stop completely and re-enable the allowlist before any LAN trial. Never turn off the whitelist on a shared server to enroll someone.
3. Use a clean process environment. Remove inherited Java option variables and extra Geyser headers as described in [setup](bridge/README.md#install-a-verified-package). Bind Bedrock to an active private IPv4 address on the host. The loopback default can check startup, but a playable connection needs the private interface. Pick a free Bedrock port. The example uses 19132. The Java listener uses a different port, 25681.

**PowerShell, same computer**

```powershell
$env:CALCITE_BEDROCK_JAVA_HOME = $JDK
$env:CALCITE_BEDROCK_BIND = Read-Host 'Private IPv4 address of this computer'
$env:CALCITE_BEDROCK_PORT = '19132'
$env:CALCITE_BEDROCK_LOCAL_TEST = '1'
$env:CALCITE_BEDROCK_UI_PLUGINS = 'bedrock_menu'
.\calcite.exe
```

Wait for both plugins to load and for `Local signaling started with Xbox authentication and protocol 779`. The Java server can start before Bedrock is ready. [Join from the player client](docs/players.md), try a chat message, use the menu, move an item and reconnect. Type `stop` at the server console and wait for a clean shutdown. Check that the same player returns with the saved inventory after another start.

## Private LAN

With the process stopped, confirm `white-list=true` and `enforce-whitelist=true`. Provision the verified profile in `whitelist.json` using its exact mapped name and UUID from a trusted enrollment. A dot-prefixed alias alone is insufficient. Keep all entries and generated identities private. Leave `CALCITE_BEDROCK_LOCAL_TEST` **unset** for LAN play. An empty value or `0` prevents startup. Use a clean shell and the host's active private address.

```sh
: "${JDK:?Set JDK}" "${PRIVATE_IPV4:?Set the server private IPv4 address}"
unset CALCITE_BEDROCK_LOCAL_TEST
export CALCITE_BEDROCK_JAVA_HOME="$JDK" CALCITE_BEDROCK_BIND="$PRIVATE_IPV4"
export CALCITE_BEDROCK_PORT=19132 CALCITE_BEDROCK_UI_PLUGINS=bedrock_menu
./calcite
```

On Windows, use the same PowerShell settings in a new terminal and omit the local test variable. Share the private host address and Bedrock port only with approved players. Public hosting, port forwarding, console clients and mobile clients have not been validated. Keep the server's generated identity and world when updating. Back up the stopped instance first.

## Plugin authors

Read the [service guide](docs/plugin-api.md) for session checks, forms, caller permissions, response handling and text fallbacks. [Build the optional session example separately](client/README.md#build-and-test). Keep it out of authorization decisions. A missing or denied service returns an unknown client type.

Geyser is maintained by the [GeyserMC contributors](https://github.com/GeyserMC/Geyser). Its unmodified standalone JAR is supplied separately and retains its own licenses and notices. This integration is independent of GeyserMC and the upstream Calcite project.
