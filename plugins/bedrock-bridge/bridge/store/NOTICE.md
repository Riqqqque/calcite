# External software

Bedrock Bridge uses [Geyser Standalone](https://geysermc.org/) for protocol translation. GeyserMC and its contributors develop Geyser. This independent Calcite integration provides the native adapters and connects authenticated Bedrock sessions to Calcite.

The plugins use a separate copy of Geyser. The operator can supply the matching JAR offline or use the bridge’s download option to fetch it from GeyserMC. This package contains no Geyser JAR or third-party dependency JARs. The adapters use their own MIT license.

The supported build is [Geyser preview 398](https://download.geysermc.org/v2/projects/geyserpreview/versions/pr.7018/builds/398) from [PR #7018](https://github.com/GeyserMC/Geyser/pull/7018). See the [source revision](https://github.com/GeyserMC/Geyser/tree/2dc8dec2dc6b8d638cd046d6377df5ecbb0715c4) and [Geyser’s MIT license](https://github.com/GeyserMC/Geyser/blob/2dc8dec2dc6b8d638cd046d6377df5ecbb0715c4/LICENSE).

Geyser’s JAR carries separate notices for its dependencies. See its `LICENSE`, `LICENSE.txt`, `LICENSE_MinecraftAuth`, `mappings/LICENSE`, `META-INF/LICENSE*`, `META-INF/NOTICE` and `META-INF/DEPENDENCIES` entries. The upstream [version catalog](https://github.com/GeyserMC/Geyser/blob/2dc8dec2dc6b8d638cd046d6377df5ecbb0715c4/gradle/libs.versions.toml) identifies the dependency versions requested by that build.

The bridge does not install a separate Floodgate plugin. Geyser and Floodgate are projects of GeyserMC. This integration has no official endorsement from GeyserMC, Mojang or Microsoft.

The native libraries include code from the [Calx runtime and standard library](https://github.com/ellipog/calx/tree/v0.1.0-nightly.202612191518). Both packages include the [Calx MIT license](Calx-LICENSE.txt). The runtime uses [Unicode data](Unicode-LICENSE.txt), [Zmij](Zmij-LICENSE.txt) and [libdeflate](libdeflate-LICENSE.txt). The corresponding notices are included with each adapter.
