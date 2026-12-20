# A Bedrock menu for Calcite plugins

This experimental consumer registers **/bedmenu**. A player asks for a crafting tip, picks one of two buttons and gets a single chat reply. If the bridge or service is unavailable, the command prints a crafting tip directly. It accepts no target, command string, account identifier or free-form input.

The consumer uses Calcite's [typed services](../../../../../docs/plugins/services.md). It needs no Geyser, Floodgate or Java dependency. The **provider** requires the matching experimental direct Bedrock pair with UI support and the patched local identity host for Java 26.4.1, protocol 779, API 1.1. This example adds no listener or external service.

## Build the consumer

Copy the full matching `plugins/sdk` tree, including its native glue, to `sdk/` in a fresh build directory. Beside it create `bedrock_menu/` with `bedrock_menu.calx`, `bedrock_ui.calx`, `bedrock_menu.toml` and `calx.toml` from here. Run the matching Calx compiler inside `bedrock_menu/`.

~~~sh
calx build --plugin --plugin-interrupt --release --safe-only bedrock_menu.calx -o bedrock_menu.dll
~~~

On Linux use `bedrock_menu.so` for the output. Stage just that platform's library and `bedrock_menu.toml` next to each other under the isolated server's `plugins/`. Follow the host's native-plugin trust policy. Native code runs in the game process. Review each binary and its source before allowing it.

For the optional UI build, set `CALCITE_BEDROCK_UI_PLUGINS=bedrock_menu` in that test process's environment before startup. Use only reviewed, restart-only callers. The variable takes 1–32 distinct, comma-separated plugin IDs matching `[a-z][a-z0-9_-]{0,63}`. Whitespace, empty entries, wildcards or duplicates invalidate the list. Absent or invalid configuration disables UI. Authentication and server admission remain independent. Use a full restart with `hot-restart=false` and `crash-keep-players=false`. The provider requests a live-only service. Menus stay off during recording, replay and on older hosts without that feature. Authentication still works. To turn it off, unset the variable and remove only the example's two staged files while stopped.

## The service

Copy `bedrock_ui.calx` to your own plugin and request `messaging`. The example also requests `commands`. From a `GlobalCtx` check `FEATURE_SERVICES`, look up `bedrock_ui` major 1 on `bedrock_identity` and use the live, joined player's `Player.raw`. See [the example](bedrock_menu.calx) for a complete command, delayed poll and region reply.

| Index and declaration | Fields | Answer |
| --- | --- | --- |
| 0 `BedrockFeatures` | `player: u64` | `i32` flags. 0 means unavailable or unknown. Mask `0x01` means a verified live Bedrock session. Mask `0x02` means a simple form can be attempted. Require both (`3`) for a new form. |
| 1 `BedrockShow` | `player: u64`, `title: String`, `body: String`, `buttons: List<String>` | `u64` ticket in 1 through 2⁶³−1 when reserved. Zero means unavailable or busy. Recheck this even if the flags were 3. |
| 2 `BedrockPoll` | `player: u64`, `request: u64` | `i32` value −1 while pending, −2 when unavailable, invalidated, closed or expired. A nonnegative result is the zero-based button index. Range-check it before using it. |

A ticket reserves a slot. Showing the form is asynchronous. The client may be in a container or another form, close the menu or leave. In these cases a button is never selected automatically. Start polling a few ticks later, stop after the first terminal result and bound retries. The example waits five ticks, then ten between attempts, up to 65 polls. It sends the selected tip only to the same live player handle. Check `BedrockPoll` directly for an existing ticket, even when flags are `1`. A busy player or an unavailable bridge worker can temporarily clear `0x02`.

Use plain text. The title and each of 1–8 button labels take 1–64 UTF-8 bytes each. The body takes 0–512. Reject malformed text, ISO controls except LF in the body, U+00A7 and bidi controls U+061C, U+200E–200F, U+202A–202E and U+2066–2069. There are no image, URL, command, JSON or text-input fields.

## Trust and lifetime

- The host inserts the **immediate** calling plugin's ID. Only allowlisted callers may query, show or poll. Never forward arbitrary requests from other plugins. The ID alone cannot distinguish a replacement plugin with the same ID. Use full restarts when changing callers or trust.
- Match the admitted connection, verified profile, current player handle including generation, and live translator session on join. Recheck the session before sending or accepting an answer. An account name, UUID pattern, login route or UI flag never grants permissions. No account identifiers, device data or session secrets are returned by this service.
- Track at most 256 UI sessions, with one active ticket per player across all callers. A successful request schedules a one-shot global task. [Calcite drops the task on outer failure](../../../../../docs/plugins/services.md). A native reservation can remain busy for up to three seconds without sending anything.
- After commit, keep the ticket for 30 monotonic seconds, including any answer. Repeated polls by its owner see the same answer until expiry. Other allowlisted callers and stale tickets see −2. After a choice or cancellation the player can open another menu. The service accepts at most two committed forms per rolling second. A bounded history retains up to 64 replies per session. It never replaces an unexpired reply. Invalidate on disconnect, quit and shutdown. Never use a late reply to complete a replacement menu. Expiry ignores subsequent input without force-closing unrelated UI.
- Respect per-player permissions again at the point of action. Treat buttons as untrusted player input. This example only sends fixed text. No links, purchases or privileged actions are performed.

## Wire and checks

Version 1.0.0 uses the [SDK service envelope](../../../../../plugins/sdk/kit.calx). Raw consumers pass only the index and an unnamed network NBT compound of at most 2,048 bytes to `service_call`. At the provider the host prepends a little-endian u32 function index, one byte for the caller ID length and the caller ID bytes. Numeric NBT values use big-endian order. Strings use Java modified UTF-8 on the wire. Enforce text limits on decoded ordinary UTF-8. Handles and tickets use Long, flags and choices use Int. The reply is a single unnamed tag.

Version 1 freezes each function's fields. Unknown, duplicate or missing keys, wrong types, malformed handles, invalid lengths, out-of-range tickets and trailing bytes fail with `bad_argument`. Additional functions require new indexes. Wrong scope, an unapproved caller or an unknown function can return `wrong_scope`, `denied` or `not_found`. A missing service, unsupported version or call error must leave gameplay usable.

Run `python -B -m unittest -v test_contract` with Python 3.11 or later for declaration, manifest and wire checks. `python -B vectors.py` prints JSON for a separate provider harness. Each row represents one independent synthetic session with its listed state. The three poll examples deliberately reuse the same input. These checks do not exercise the live server.

For a consumer test with the matching SDK, run the following from this example directory. Keep the scratch directory outside this source tree. Point `SDK` to the patched SDK and `PROBE` to a new directory.

~~~sh
python -B test/prepare.py "$PROBE" --sdk "$SDK"
cd "$PROBE"
calx run runner.calx
~~~

The fixture drives the generated command, task and message handlers through an in-memory host table. Its 18 cases check exact request bytes, immediate and delayed selection, malformed replies, closed and expired menus, disconnects, unavailable services, console use and bounded retries. Keep the fixture separate from the four consumer build files. Never install the test harness.

For integration, check a real Bedrock button press, close, timeout, busy inventory, disconnect and rejoin, two distinct callers, a Java client and a disabled service. Also test an aborted command before dispatch. Only one tip may arrive, and no form should appear after rollback or on another session.

[Geyser](https://geysermc.org/wiki/geyser/api/) and [Floodgate](https://geysermc.org/wiki/floodgate/api/) expose player queries and forms. This menu uses `bedrock_ui` for live capability checks and [Cumulus SimpleForm](https://geysermc.org/wiki/geyser/forms/) choices. A plugin that only needs to recognize a verified session can use the [read-only session lookup](../../README.md#optional-session-lookup) instead. It has its own allowlist and grants no form access. Both services require a joined player. There is no pre-login lookup, account linking, device fingerprinting or binary compatibility with Paper plugins.
