# Bedrock plugins for Calcite

For public access, domains, sign-in choices and custom heads, see [Store installation](../README.md#install-the-two-store-files). The steps below describe an isolated Xbox-mode test with loose files. For Java sign-in instead, use [Bridge alone](../README.md#bridge-alone).

This experimental plugin pair runs Geyser inside Calcite. The `bedrock` plugin owns the translator and listener. The `bedrock_identity` plugin binds each verified Xbox login to its own local Java connection. The two plugins share one embedded JVM. There is no separate proxy or Velocity service. The Java listener keeps normal online authentication.

Use Calcite [`8d8a1bb5`](https://github.com/ellipog/calcite/commit/8d8a1bb50fc54ac36b9d13b7d3beebdd34a9d755) or a compatible newer build. See [installation](../README.md#install-the-two-store-files) for the packaged plugins. The server needs the trusted `local:identity` target, `server_started.game_port`, the local chat relay and live service exports. The provider is disabled by default. Both plugins are native code and run with the server’s permissions.

Linux needs `memfd_create`, file sealing and readable `/proc/self/cmdline` and `/proc/self/fd`. The identity plugin opens a sealed memory file for its temporary login material. If the OS blocks these features, startup fails. Windows uses a private file with automatic deletion on close.

On Linux the embedded JVM keeps its counters in memory. This prevents HotSpot’s shared counter setup from briefly changing the working directory while Calcite saves the world. Tools such as jstat cannot use the shared counter file for this JVM.

## Install a verified package

For two packed `.calcite` files use the [Store install steps](../README.md#install-the-two-store-files). The rest of this section describes the loose source build.

Follow the [build steps](#build-from-source) first. Keep your server, compiler scratch space and verified package in three different directories. Use a disposable test world.

1. Start with an isolated, stopped test instance. Read the [Minecraft EULA](https://aka.ms/MinecraftEULA). If you agree, put `eula=true` on one line in the new server folder’s `eula.txt`, saved as UTF-8 without a BOM. Keep each server’s EULA, keys, account data and worlds out of the build. Back up the settings, plugins and world before updating an existing instance.
2. Put the new `calcite.exe` or `calcite` in the test server directory. Run `python -B package.py verify --output "$OUTPUT"` from this directory (`python3` on Linux). Use the absolute path to the output containing `SHA256SUMS`. Keep the complete package for verification. Its checksums detect file changes. Review the source and verify the origin of your inputs independently.
3. Copy the **contents** of the verified `plugins/` folder into the server's `plugins/` directory. Keep both libraries and both TOML files in its root. Keep the JARs in the two subdirectories exactly as supplied. Never copy a running server's generated files into another installation.
4. For a fresh, private test instance, set these values in `calcite.properties`. Only trust the two reviewed native plugins. An existing installation may need to retain unrelated approved plugin IDs.

```properties
local-identity-provider=bedrock_identity
trusted-plugins=bedrock,bedrock_identity
require-trusted-plugins=true
velocity-forwarding=false
hot-restart=false
crash-keep-players=false
compile-source-plugins=false
record-inputs=false
auto-update=off
auto-upgrade=false
heartbeat=false
profile-upload=false
```

   Use a full stop and start. The bridge requires Calcite to own its Java listener directly. Disable player handoff for this instance. The supervisor may stay enabled. Its socket gate and a hot handoff both prevent activation.

5. In `server.properties`, keep the Java listener local for this test. These settings leave authentication and signed-profile checks enabled. The Java port below is an example. Calcite passes the actual bound port into `Bootstrap.start(int)` during startup. No second Java port setting is needed.

```properties
server-ip=127.0.0.1
server-port=25681
online-mode=true
enforce-secure-profile=true
enable-query=false
enable-rcon=false
management-server-enabled=false
hide-online-players=true
white-list=true
enforce-whitelist=true
log-ips=false
```

6. For same-computer testing set `CALCITE_BEDROCK_LOCAL_TEST=1` before starting. This restricts Bedrock admission to this device. See [first start](../README.md#first-start) for initial enrollment on a fresh test server. The listener still binds to the chosen address. For a private LAN, set `access = "lan"` in `plugins/bedrock/config.toml`, leave `CALCITE_BEDROCK_LOCAL_TEST` unset, set `white-list=true` in `server.properties` and follow the [verified profile lookup](../README.md#whitelist-a-bedrock-player) for new players. See [LAN setup](../README.md#private-lan). Keep existing allowlists. Clear `JAVA_TOOL_OPTIONS`, `_JAVA_OPTIONS`, `JDK_JAVA_OPTIONS`, `CLASSPATH` and `GEYSER_ADDITIONAL_HEADERS` from the child process. Set the following variables for that process only. Use the local JDK and network interface specific to the test host. These steps leave router, firewall and global environment settings untouched.

| Variable | Value |
| --- | --- |
| `CALCITE_BEDROCK_JAVA_HOME` | Absolute path to the matching x64 HotSpot JDK 21 root |
| `CALCITE_BEDROCK_BIND` | For this test use an active private IPv4 address on this host. Loopback is useful only for startup checks. Fresh Store installations listen on all IPv4 interfaces by default. |
| `CALCITE_BEDROCK_PORT` | Optional Bedrock listener port. Defaults to 19132 when absent. Use one to five decimal digits, a value from 1 through 65535 and a port distinct from the Java port. An empty string, whitespace, a sign or a conflicting port prevents startup. |
| `CALCITE_BEDROCK_LOCAL_TEST` | Leave unset for LAN use. Set to exactly `1` to admit only clients on the same computer and enable fixed diagnostic milestones. Any other value, including an empty string, `0` or whitespace, prevents Bedrock startup. |

7. Start the matching host from the server directory with `.\calcite.exe` in PowerShell or `./calcite` on Linux. Wait for both plugins to load, the local signaling message with Xbox authentication and `Bridge startup completed.` In Bedrock, connect to the selected private address and Bedrock port. Check an actual join, inventory, movement, chat behavior and a disconnect/reconnect before relying on the result.

## Limits and recovery

- On Windows, a hosting panel with a piped console can leave Java waiting for the console reader. If the Bridge startup banner never appears, press Enter once in the console or send a blank line. Verify the banner before joining. This can recur on each unattended start.
- For Xbox sign-in, use a blank `server-ip=`, `127.0.0.1` or `0.0.0.0`. If Java should be accessible only to the local Bridge, keep it on `127.0.0.1`. Bedrock's public listener has its own address.
- Never replace a running server’s plugin files. Stop the process and keep a backup of the server, configuration, plugins and world before changing versions.
- On Linux the bridge needs read access to `/proc/self/cmdline` to distinguish a live server from a replay. If the file is unavailable, the Bedrock worker stays off and Java continues running.
- This test uses a private IPv4 LAN. For public hosting use the [public settings](../README.md#public-access-and-domains). IPv6 listener addresses are unsupported.
- Java sees a loopback connection for each translated player. IP-based admission, bans and connection throttles can affect multiple Bedrock players together. Keep this in mind when testing concurrent joins.
- In Xbox mode the [chat adapter](src/java/BedrockInbox.java) sends ordinary Bedrock text over the authenticated bridge. In Java mode chat is read-only with secure profiles. Java players see a labeled, server-delivered message. Java account-based mutes, reporting and commands that need a Java signature have limits. Java chat and its signing checks stay on their normal path. The bridge also delays reads during login until the translator has configured compression.
- This identity mapping does not provide Java account linking or a global skin upload service. Do not assume Java skin parity.

The server must be online for authentication and may fetch game assets on first startup. Leave the Geyser extensions directory empty. Keep the generated NetherNet identity private and preserve it across restarts. Do not share runtime directories, traces, saved identities or keys.

An Xbox-mode guest on a whitelisted server needs an entry for the Xbox account signed in to the Bedrock client. Use the [verified profile lookup](../README.md#whitelist-a-bedrock-player) with the player's exact Xbox gamertag. This works on a private LAN and on the same computer. An uncached guest alias cannot be resolved by Mojang. Use an administrator-reviewed UUID and the mapped name while the server is stopped. Keep the whitelist enabled. Never guess the account from a display name.

Both manifests set `reloadable = false`. Use a full process restart for updates. A JVM cannot be reinitialized safely through plugin reload. To disable the route, clear `local-identity-provider` and restart the process. To roll back, stop the test process, restore the previous plugin files, server and configuration from backup, and check a normal Java login. Preserve the test world's save and player data separately.

## Optional menu

Verify the two-plugin package first. The [menu example](src/bedrock_menu/README.md) has a separate build directory and checksums. Verify it separately, then copy just its library and TOML beside the pair in the private server’s `plugins/` directory. For this three-plugin test, use `trusted-plugins=bedrock,bedrock_identity,bedrock_menu` and set `CALCITE_BEDROCK_UI_PLUGINS=bedrock_menu` in the server process. Restart fully. A non-operator can use `/bedmenu` in game to choose one of two crafting tips. If a service is unavailable, the command can show a plain text tip. A form that is already visible can stay open after its 30-second deadline. The bridge ignores a late answer.

Recording and replay disable the optional service. The provider calls `service_export("live:bedrock_ui", "1.0.0")`. Consumers still look up `bedrock_ui`. For the two-plugin test, leave the UI allowlist unset and omit both menu files.

## Optional session lookup

A plugin can ask whether a current player is using this bridge without permission to send forms. Enable the read-only service by setting `CALCITE_BEDROCK_SESSION_PLUGINS=bedclient` for the test process and installing the separate `bedclient` example. Use a single build per plugin ID. Only add the ID to `trusted-plugins` if you have reviewed and are loading its native build. A sandboxed WebAssembly plugin needs a working Wasmtime runtime on the host.

Run `/bedclient` after joining. It checks only the sender. The service reports either a verified Bedrock session or an unknown result. Treat a missing plugin, expired handle or unavailable service as unknown. Keep account access and moderation decisions independent of this hint.

The two allowlists are independent. Each starts disabled. Use a comma-separated list of 1 to 32 different plugin IDs, without spaces. An invalid entry disables the entire list. Trust every installed version of each allowed ID, including upgrades, since the ID persists across reloads. A permitted caller can check any live player handle it knows. The query returns no name, UUID, account number, address or form data.

Consumers use `GlobalCtx` and look up `bedrock_session` version `^1` on `bedrock_identity`. Index zero takes a single Long field called `player`. Only a single Int tag equal to 1 confirms this connection. Treat all other replies as unknown. The host keeps this service off during recording and replay. No Java form worker is required for the lookup alone.

## Build from source

The build runs offline with Python 3.11+, the matching native Calx compiler, its toolchain, the server SDK, JDK 21 and a previously verified Geyser JAR. No CMake, SDK header distribution, system install or separately managed proxy process is required.

| Input | Expected version or location |
| --- | --- |
| CALX | Absolute path to the Calx executable, `0.1.0-nightly.202612191518` |
| SDK | The `plugins/sdk` directory in this branch. The plugin ABI is 1.1. The server targets Java 26.4.1, protocol 779. |
| JDK | A full 64-bit HotSpot JDK 21 matching the OS and architecture. On Windows use a local drive path. On Linux use the real directory rather than a symlink. |
| GEYSER | Absolute path to the verified Geyser standalone preview for Bedrock 26.71, protocol 2259. |
| WORK | New private scratch directory for this build's object files, generated adapters, temporary headers, compiler cache and any PDBs |
| OUTPUT | New private package directory containing only `plugins/` and `SHA256SUMS` |

Use the compiler and matching LLVM 23.1.5 toolchain from the [pinned Calx release](https://github.com/ellipog/calx/releases/tag/v0.1.0-nightly.202612191518). Select the x64 archives for your platform. The Windows toolchain name includes `llvm-mingw-20261104`.

The [standalone build](https://download.geysermc.org/v2/projects/geyserpreview/versions/pr.7018/builds/398/downloads/standalone) is Geyser preview 398 from [Geyser PR 7018](https://github.com/GeyserMC/Geyser/pull/7018) at commit `2dc8dec2dc6b8d638cd046d6377df5ecbb0715c4`. Check the [digest and revision](store/SOURCES.md) before use. If the download expires, obtain a trusted copy of that exact JAR.

Use canonical absolute paths without links or junctions. WORK and OUTPUT must have existing parents and be outside this source tree. Use fresh paths on each retry. Build on each target platform with its own compiler and JDK. Run the commands with one build at a time under the host's resource limits. The examples assume shell variables named as in the table.

**Windows PowerShell**

```powershell
$inputs = @('--calx', $CALX, '--sdk', $SDK, '--jdk', $JDK, '--geyser', $GEYSER)
python -B package.py check @inputs
if ($LASTEXITCODE -ne 0) { throw 'Check the build inputs' }
python -B package.py build @inputs --work $WORK --output $OUTPUT
if ($LASTEXITCODE -ne 0) { throw 'Build or verification failed' }
python -B package.py verify --output $OUTPUT
```

**Linux**

```sh
set -eu
set -- --calx "$CALX" --sdk "$SDK" --jdk "$JDK" --geyser "$GEYSER"
python3 -B package.py check "$@"
nice -n 10 python3 -B package.py build "$@" --work "$WORK" --output "$OUTPUT"
python3 -B package.py verify --output "$OUTPUT"
```

The input check pins the SDK header, manifests and original 64,193,493-byte preview JAR. The JAR SHA-256 is `98f598a626cdcee4546077f2fb760676fa109750ec58e87c77c10212e70347c0`. Geyser is copied unmodified, including the embedded licenses and notices.

The native callbacks must run in Calcite's bound Calx invocation context. The builder invokes `calx check`, then `calx build --plugin --plugin-interrupt --release --allow-unsafe` for each wrapper. A plain C DLL or shared object cannot supply the Calx binding. Verification inspects the native exports without loading the libraries. It requires the Calx entry points, the five Calcite ABI functions, and the identity plugin's eight common JNI functions. Linux requires three additional JNI functions for sealed memory files. The Windows build must omit those three exports. The translator library and `bridge.jar` must both support cancellation during startup. Replace them together while stopped.

The Java build compiles Identity, BedrockInbox, BedrockForms and WhitelistLookup into identity.jar, then Bootstrap and FloodgateSkinUploader into bridge.jar. Verification restricts these JARs to the expected Java 21 classes and their nested types.

```text
plugins/
  bedrock.dll                 (bedrock.so on Linux)
  bedrock.toml
  bedrock_identity.dll        (bedrock_identity.so on Linux)
  bedrock_identity.toml
  bedrock/
    bridge.jar
    geyser.jar
  bedrock_identity/
    identity.jar
```

The pristine pair contains exactly these seven files. To build the optional example from the same source directory, supply two fresh paths. Use the same patched SDK. These commands use shell variables. In PowerShell use `python` for Python 3.11+ and check `$LASTEXITCODE` after each step.

```sh
python3 -B menu.py build --calx "$CALX" --sdk "$SDK" --work "$MENU_WORK" --output "$MENU_OUTPUT"
python3 -B menu.py verify --output "$MENU_OUTPUT"
```

The separate menu package contains `plugins/bedrock_menu.toml` and either `plugins/bedrock_menu.dll` or `plugins/bedrock_menu.so`. A failed build may leave a private scratch directory and an incomplete `.pending` tree. Keep both out of deployments. A successful package check establishes file integrity and structure only. Test the actual host and client together before treating login, chat, reconnect or restart behavior as verified.
