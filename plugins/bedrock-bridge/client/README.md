# Check your own Bedrock session

`/bedclient` takes no arguments. The [plugin](src/bedclient/bedclient.calx)
replies to the command sender with one of two messages.

* **You are connected through the Bedrock bridge.** The identity provider
  confirmed this connection.
* **Your client type is unknown.** No confirmation was available. A Java
  connection, missing provider, unapproved caller and expired session all give
  this answer.

Console and RCON receive **Run this command in game.** They never query a
player. Switching Xbox accounts starts a different session. The plugin stores no results and reads no names, addresses or account
IDs. This is a display hint. Keep permissions and admission decisions separate.

## Install

1. Use the matching Calcite build and [identity adapter with session
   lookup](../bridge/README.md#optional-session-lookup). Keep online mode and secure profiles enabled.
2. With the server stopped, copy the contents of **one** package's `plugins`
   folder to the server's `plugins` folder. Remove the previous `bedclient`
   binary when changing formats. Keep `bedclient.toml` next to exactly one binary.
   * For Wasm, use `bedclient.wasm` and select `bedclient` in
     `wasm-plugins` in `calcite.properties`. Remove any test-only
     `bedclient` entry from `trusted-plugins`.
   * For native, review the platform-specific `bedclient.dll` or
     `bedclient.so` and add `bedclient` to `trusted-plugins` if required by
     the server's policy. Remove `bedclient` from `wasm-plugins` or the loader
     will refuse the native-only plugin. Keep the bridge's existing entries.
3. The example requests `commands` and `messaging`, both granted by default.
   Set `CALCITE_BEDROCK_SESSION_PLUGINS=bedclient`
   in the server's environment before startup. If other callers already use
   this option, append the ID with a comma and no spaces. A UI allowlist is
   unnecessary. The provider authorizes the plugin ID, so review replacements
   even when they reuse an approved ID.
4. Restart the test instance with `send_command_feedback` enabled. Try the
   command on a Bedrock connection and after reconnecting. Compare a Java
   connection and a console invocation.
   Removing the caller from the allowlist and restarting should produce the
   same unknown result for either client.

## What the caller trusts

Calcite derives the sender from the command source in
`src/server/network.calx` (`plugin_context`) and checks that the player's
current slot still matches. This example uses that sender exclusively. It
accepts no target argument and passes the entire opaque handle, including its
generation, to the provider for the live session check.

Each invocation uses `GlobalCtx`, checks `FEATURE_SERVICES`, and looks up
`bedrock_session` at `^1` on `bedrock_identity`. Function 0 takes the shared
[`BedrockSession` declaration](src/bedclient/bedrock_session.calx). The SDK's
generic integer conversion accepts narrower NBT types, so the caller uses
`call_service` and matches only a complete `Tag.Int(1)` response. Failed calls,
malformed results and all other values give the same unknown response.

## Build and test

Run from this directory with Python 3.11+, Node.js, Calx
`0.1.0-nightly.202612191518`, the `plugins/sdk` directory in this branch and `wasm-ld`.
The script checks the SDK and shared declaration against their pinned hashes.
The compiler and work directory should be outside your user profile when
packaging, since diagnostic strings can include local paths.

```sh
python -B check.py --calx "$CALX" --sdk "$SDK" --work-parent "$WORK" --wasm-bin "$WASM_BIN" --output "$OUT"
python -B check.py --verify "$OUT"
python -B -m unittest test.test_package
```

`WORK` is an existing temporary parent. `OUT` must be new. Omit `--wasm-bin`
if the linker is already on PATH. Omit `--output` to run tests without retaining
artifacts. The native package targets the machine running the compiler.

The offline tests run the compiled native guest in a Calx test host and the
compiled Wasm guest in Node's WebAssembly engine without WASI. Both receive
the same 30 synthetic cases. They check the exact registration, lookup,
sender handle, request, response type and reply. Error cases include valid
bytes left in failed output buffers, a stale generation, forged arguments,
scope and capability errors, missing services and malformed NBT.

Only after both guests pass does the script stage separate `native` and `wasm`
directories. Each has a `plugins` directory and `SHA256SUMS`. Running
`--verify` checks their structure, format markers, manifests and checksums
without loading code. It does not establish provenance. The fixture tests
do not exercise the actual Calcite host, Wasmtime or a game client.
The package unit tests use non-executable byte fixtures for the format and
integrity checks. They also cover rejection of profile paths and mixed outputs.
