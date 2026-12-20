# Build the two Store packages

These steps are for maintainers. For installation, see [the server setup guide](../../README.md#install-the-two-store-files).

Use a clean checkout of the plugin branch. Each native target needs its own x64 system, a matching Calcite SDK, Calx, a 64-bit HotSpot JDK 21 with JNI headers, Python 3.11 or later and the exact [Geyser Standalone preview](SOURCES.md). Keep the JDK version consistent between builds and tests. The preview JAR stays outside the packages.

## Build once on Windows and once on Linux

Run from `plugins/bedrock-bridge/bridge`. Use absolute paths without parent-directory segments. Set `CALX` to the compiler executable, `SDK` to the checked-out `plugins/sdk` directory, `JDK` to the JDK home and `GEYSER` to the verified JAR. Give `WORK` and `STAGE` separate, unused directory names outside the source tree. Their parents must exist.

```sh
python -B store.py stage --calx "$CALX" --sdk "$SDK" --jdk "$JDK" --geyser "$GEYSER" --work "$WORK" --output "$STAGE"
python -I -B test/run.py --jdk "$JDK" --geyser "$GEYSER" --identity "$STAGE/identity.jar" --bridge "$STAGE/bridge.jar"
```

The commands work in a POSIX shell and in PowerShell with variables set in that shell. Check the output for both native libraries, both adapter JARs and `SHA256SUMS`. Transfer each complete staging folder privately. Keep the Windows and Linux folders separate.

## Pack and verify

Use the same source revision. Point `CALCITE` to the server executable with the packaging command. Set `WINDOWS` and `LINUX` to the two staging directories. Choose a fresh directory for `OUT`.

```sh
python -B store.py pack --calcite "$CALCITE" --windows "$WINDOWS" --linux "$LINUX" --output "$OUT"
```

The packer checks the staged hashes, invokes Calcite's `--pack-plugin` and compares every archive entry to its input. Keep the resulting `SHA256SUMS` for verification. Install only `bedrock.calcite` and `bedrock_identity.calcite` in a clean test server. The expanded directories are build inputs.

Before publishing, validate both archives, start them together on both systems, and check sign-in, access control, chat and reconnection. Preserve the licenses and [attribution](NOTICE.md). Never include a server world, a player profile, private configuration or a cached Geyser JAR.
