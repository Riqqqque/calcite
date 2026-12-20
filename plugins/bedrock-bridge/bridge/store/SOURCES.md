# Bedrock Bridge dependencies

The adapters load Geyser Standalone as an external runtime dependency. Use the same JAR to compile the Java adapter and to run it. The plugin packages carry the adapter code only. They omit the Geyser JAR and its third-party libraries.

## Pinned Geyser preview

| Field | Value |
| --- | --- |
| Source | [GeyserMC/Geyser PR #7018](https://github.com/GeyserMC/Geyser/pull/7018) |
| Revision | [`2dc8dec2dc6b8d638cd046d6377df5ecbb0715c4`](https://github.com/GeyserMC/Geyser/tree/2dc8dec2dc6b8d638cd046d6377df5ecbb0715c4) |
| Artifact | [Geyser preview 398, standalone](https://download.geysermc.org/v2/projects/geyserpreview/versions/pr.7018/builds/398/downloads/standalone) |
| Published checksum | [Build metadata](https://download.geysermc.org/v2/projects/geyserpreview/versions/pr.7018/builds/398) under `downloads.standalone.sha256` |
| Length | 64,193,493 bytes |
| SHA-256 | `98f598a626cdcee4546077f2fb760676fa109750ec58e87c77c10212e70347c0` |
| License | [GeyserMC MIT license](https://github.com/GeyserMC/Geyser/blob/2dc8dec2dc6b8d638cd046d6377df5ecbb0715c4/LICENSE) |

Use the bridge’s download option or obtain the artifact directly from GeyserMC and provide it offline. Preview links may expire. A CI artifact built from the same commit can differ byte for byte. Keep the checksum pinned until a replacement has been reviewed and tested.

To verify an offline copy without running it, save this as `verify_geyser.py` and run `python verify_geyser.py Geyser-Standalone.jar` with Python 3.

```python
from hashlib import sha256
from pathlib import Path
import sys
import zipfile

path = Path(sys.argv[1])
if path.stat().st_size != 64193493:
    raise SystemExit("Wrong Geyser file size")
digest = sha256()
with path.open("rb") as stream:
    for chunk in iter(lambda: stream.read(1024 * 1024), b""):
        digest.update(chunk)
if digest.hexdigest() != "98f598a626cdcee4546077f2fb760676fa109750ec58e87c77c10212e70347c0":
    raise SystemExit("Wrong Geyser digest")
with zipfile.ZipFile(path) as archive:
    revision = b"git.commit.id=2dc8dec2dc6b8d638cd046d6377df5ecbb0715c4"
    if revision not in archive.read("git.properties").splitlines():
        raise SystemExit("Wrong Geyser revision")
print("Verified Geyser preview 398")
```

## Sources for selected components inside Geyser

Geyser publishes its [version catalog](https://github.com/GeyserMC/Geyser/blob/2dc8dec2dc6b8d638cd046d6377df5ecbb0715c4/gradle/libs.versions.toml) with the source. The dependencies have their own licenses. These links cover selected components.

* [MinecraftAuth 5.0.0](https://github.com/RaphiMC/MinecraftAuth/tree/e78c8b735b7cfc142b4a6f547d39ce1d71a170f4) by RK_01/RaphiMC and contributors is licensed under [LGPL 3.0 or later](https://github.com/RaphiMC/MinecraftAuth/blob/e78c8b735b7cfc142b4a6f547d39ce1d71a170f4/LICENSE). The repository includes its build scripts. The [Maven Central source archive](https://repo.maven.apache.org/maven2/net/raphimc/MinecraftAuth/5.0.0/MinecraftAuth-5.0.0-sources.jar) has SHA-256 `ec1a49f3f4782de65f04cdb00056fba3461cc4ca5d10592cb91110c2a7fed325`.
* [libdatachannel-java](https://github.com/opencollab-incubator/libdatachannel-java/tree/0167dc54ac4ae6437965cef679e1a3d5a6de76f8) supplies Java bindings and native networking support. Its pinned native sources include [libdatachannel](https://github.com/opencollab-incubator/libdatachannel/tree/2e5cd2ff4a7ebfdcc057a31b49e21892873cd86f) and [libjuice](https://github.com/opencollab-incubator/libjuice/tree/12d9dfbc7db2ad5831f3af5f95db529a030bd45a). Fetch the Java repository at that revision with recursive submodules to inspect the matching native build inputs.

If you distribute a server image or archive, leave the runtime dependency out of it. Bundling a cached JAR would redistribute Geyser and its dependencies and requires a separate review.

## Native runtime

The x64 builds use [Calx 0.1.0-nightly.202612191518](https://github.com/ellipog/calx/tree/v0.1.0-nightly.202612191518). Keep its [license](Calx-LICENSE.txt) with the additional notices for these runtime sources.

| Source | Notice |
| --- | --- |
| [calx_case.c](https://github.com/ellipog/calx/blob/v0.1.0-nightly.202612191518/runtime/calx_case.c#L21-L51) | [Unicode](Unicode-LICENSE.txt) |
| [calx_float.c](https://github.com/ellipog/calx/blob/v0.1.0-nightly.202612191518/runtime/calx_float.c#L24-L39) | [Zmij](Zmij-LICENSE.txt) |
| [calx_zlib.c](https://github.com/ellipog/calx/blob/v0.1.0-nightly.202612191518/runtime/calx_zlib.c#L28-L44) | [libdeflate](libdeflate-LICENSE.txt) |
