"""Build Bedrock Bridge for the Calcite Store against the published Identity package."""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tomllib
import zipfile

from exports import require, validate
import package as pair

HERE = Path(__file__).resolve().parent
STORE = HERE / "store"
TARGETS = {"linux-x64": ".so", "windows-x64": ".dll"}
JARS = {"bedrock": "bridge.jar", "bedrock_identity": "identity.jar"}


def runtime_loader(args, env, target, native, jars):
    """Pin both adapter JARs and the matching identity image inside the native entry point."""
    src = pair.SOURCE / "java/Bundle.java"
    require(pair.plain(src) < 65536, "Unexpected package loader size")
    body = src.read_text(encoding="utf8")
    values = {
        "TARGET": target, "LIBRARY": target + TARGETS[target], "NATIVE": pair.digest(native),
        "IDENTITY": pair.digest(jars / "bedrock_identity/identity.jar"),
        "BRIDGE": pair.digest(jars / "bedrock/bridge.jar"), "GEYSER": pair.GEYSER,
    }
    for key, value in values.items():
        token = f"@{key}@"
        require(body.count(token) == 1, f"Missing loader field {key}")
        body = body.replace(token, value)
    work = args.work / "loader"
    work.mkdir()
    (work / "Bundle.java").write_text(body, encoding="utf8", newline="\n")
    pair.run([args.jdk / "bin" / ("javac" + pair.EXE), "-J-Xmx192m", "-J-XX:ActiveProcessorCount=2",
              "-proc:none", "--release", "21", "-encoding", "UTF-8", "-d", work, "Bundle.java"], work, env)
    compiled = work / "org/calcite/bedrock/Bundle.class"
    require(list(work.rglob("*.class")) == [compiled] and 0 < pair.plain(compiled) < 65536,
            "The runtime loader must be a single class")
    data = compiled.read_bytes()
    header = work / "bedrock_bundle.h"
    with header.open("x", encoding="ascii", newline="\n") as out:
        out.write("#define BEDROCK_BUNDLE 1\nstatic const unsigned char bundle_class[] = {\n")
        for i in range(0, len(data), 16):
            out.write(", ".join(f"0x{byte:02x}" for byte in data[i:i+16]) + ",\n")
        out.write("};\n")
    return header


def neutral_paths(image, compiler, work):
    """Keep compiler source locations useful without shipping local directory names."""
    data = image.read_bytes()
    for directory in (compiler.resolve().parent.parent, work.resolve()):
        for name in {str(directory), directory.as_posix()}:
            prefix = name.encode()
            require(len(prefix) >= 6, "Choose a dedicated build directory")
            data = data.replace(prefix, b"build".ljust(len(prefix), b"/"))
    for directory in (Path.home(), HERE, work.resolve()):
        for name in {str(directory), directory.as_posix()}:
            require(name.lower().encode() not in data.lower(), "Local directory remains in Bridge")
    require(len(data) == image.stat().st_size, "Unexpected change to binary layout")
    image.write_bytes(data)


def stage(args):
    """No host binary, downloaded dependency or user data goes in the upload."""
    require((pair.WINDOWS or sys.platform == "linux") and pair.ARCH in ("amd64", "x86_64"),
            "Use a native x64 Windows or Linux host")
    target = "windows-x64" if pair.WINDOWS else "linux-x64"
    env = {k: v for k, v in os.environ.items() if k not in (
        "_JAVA_OPTIONS", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "JDK_JAVAC_OPTIONS", "CLASSPATH")}
    env.update(CALX_NO_UPDATE_CHECK="1", CALX_CHECK_THREADS="1", NUMBER_OF_PROCESSORS="2")
    headers = pair.inputs(args, env)
    pair.fresh(args.work)
    pair.fresh(args.output)
    require(args.work != args.output, "Use separate build and staging directories")
    args.work.mkdir(mode=0o700)
    (args.work / "cache").mkdir()
    env.update(CALX_CACHE=str(args.work / "cache"), CALX_CACHE_MB="512", CALX_LTO="0", CALX_LTO_JOBS="1")
    jars = args.work / "adapters"
    for name in JARS:
        (jars / name).mkdir(parents=True)
    pair.build_java(args, jars, env)
    # Pin the exact Store binaries. A local rebuild can have a different native hash
    # and would prevent existing Xbox installations from starting after this update.
    pair.plain(args.identity)
    require(pair.digest(args.identity) == "f16fcd4f6b7146116badf79ccc32459937ada73a3a64640d9085483004756d6f",
            "Use the published Bedrock Identity 0.3.1 archive")
    identity = args.work / ("bedrock_identity" + TARGETS[target])
    with zipfile.ZipFile(args.identity) as archive:
        identity.write_bytes(archive.read("native/" + target + TARGETS[target]))
        (jars / "bedrock_identity/identity.jar").write_bytes(archive.read(f"src/runtime/{target}/identity.jar"))
    loader = runtime_loader(args, env, target, identity, jars)
    bridge = pair.build_native(args, "bedrock", [*headers, loader], env)
    neutral_paths(bridge, args.calx, args.work)
    args.output.mkdir(mode=0o700)
    for path in (identity, bridge, *(jars / k / v for k, v in JARS.items())):
        shutil.copyfile(path, args.output / path.name)
    receipt = verify_target(args.output, target)
    (args.output / "SHA256SUMS").write_bytes(receipt)
    print(f"Staged {target} native libraries and adapters.")


def verify_target(folder, target):
    pair.plain(folder, True)
    suffix = TARGETS[target]
    identity = folder / ("bedrock_identity" + suffix)
    files = []
    for name, jar in JARS.items():
        image = folder / (name + suffix)
        require(64 <= pair.plain(image) <= 16 << 20, "Unexpected native library size")
        validate(image.read_bytes(), name, target == "windows-x64", False)
        pair.verify_java(folder / jar, pair.JARS[f"{name}/{jar}"])
        files.extend([image, folder / jar])
    bridge = (folder / ("bedrock" + suffix)).read_bytes()
    for pin in (pair.GEYSER, pair.digest(identity), *(pair.digest(folder / jar) for jar in JARS.values())):
        require(pin.encode("ascii") in bridge, "Adapter from a different build")
    return "".join(f"{pair.digest(p)}  {p.name}\n" for p in sorted(files)).encode("ascii")


def text_file(path, limit=65536):
    require(pair.plain(path) <= limit, f"Oversized {path.name}")
    return path.read_text("utf8").rstrip() + "\n"


def package_files(plugin, targets):
    """Use an allowlist, including only explicit runtime components and readable source."""
    base = pair.SOURCE / plugin
    sidecar = base / (plugin + ".toml")
    pair.pin_text(sidecar, pair.MANIFESTS[plugin])
    listing = STORE / plugin
    manifest = text_file(sidecar) + "\n" + text_file(listing / "listing.toml")
    fields = tomllib.loads(manifest)
    require(fields["id"] == plugin and fields["version"] == "0.3.2"
            and fields["directory"]["description_file"] == "assets/description.md"
            and len(manifest.encode()) <= 16384, "Unexpected directory manifest")
    files = {"plugin.toml": manifest.encode(), "assets/description.md": text_file(listing / "description.md").encode(),
             "src/LICENSE": text_file(HERE.parents[2] / "LICENSE").encode(),
             "src/NOTICE.md": text_file(STORE / "NOTICE.md").encode(),
             "src/Calx-LICENSE.txt": text_file(STORE / "Calx-LICENSE.txt").encode(),
             "src/Geyser-LICENSE.txt": text_file(STORE / "Geyser-LICENSE.txt").encode()}
    for license_name in ("Unicode-LICENSE.txt", "Zmij-LICENSE.txt", "libdeflate-LICENSE.txt"):
        files["src/" + license_name] = text_file(STORE / license_name).encode()
    for entry in (plugin + ".calx", "native.c", "calx.toml"):
        files["src/" + entry] = text_file(base / entry, 256 * 1024).encode()
    jar = JARS[plugin]
    sources = pair.java_sources(pair.JARS[f"{plugin}/{jar}"])
    if plugin == "bedrock":
        sources.append(pair.SOURCE / "java/Bundle.java")
    for source in sources:
        files["src/java/" + source.name] = text_file(source, 256 * 1024).encode()
    for target, folder in targets.items():
        suffix = TARGETS[target]
        files[f"native/{target}{suffix}"] = (folder / (plugin + suffix)).read_bytes()
        files[f"src/runtime/{target}/{jar}"] = (folder / jar).read_bytes()
    return files


def pack(args):
    pair.plain(args.calcite)
    pair.fresh(args.output)
    targets = {"linux-x64": args.linux, "windows-x64": args.windows}
    for target, folder in targets.items():
        sums = folder / "SHA256SUMS"
        require(pair.plain(sums) < 1024 and sums.read_bytes() == verify_target(folder, target),
                "Use a verified staging directory")
    args.output.mkdir(mode=0o700)
    plugin = "bedrock"
    files = package_files(plugin, targets)
    root = args.output / plugin
    for name, contents in files.items():
        path = root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        with path.open("xb") as stream:
            stream.write(contents)
    pair.run([args.calcite, "--pack-plugin", plugin], args.output, dict(os.environ))
    output = root.with_suffix(".calcite")
    require(pair.plain(output) < 128 << 20, "Bundle too large")
    with zipfile.ZipFile(output) as archive:
        require(sorted(archive.namelist()) == sorted(files), "Unexpected package contents")
        for entry in archive.infolist():
            require(entry.file_size == len(files[entry.filename])
                    and archive.read(entry) == files[entry.filename], "Archive bytes do not match staging")
    receipt = f"{pair.digest(output)}  {output.name}\n"
    (args.output / "SHA256SUMS").write_bytes(receipt.encode("ascii"))
    print(receipt, end="")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    build = commands.add_parser("stage", help="Stage Bridge with the published Identity binaries")
    combine = commands.add_parser("pack", help="Combine verified targets into one Bridge archive")
    for key in ("calx", "sdk", "jdk", "geyser", "identity", "work", "output"):
        build.add_argument("--" + key, type=Path, required=True)
    for key in ("calcite", "windows", "linux", "output"):
        combine.add_argument("--" + key, type=Path, required=True)
    args = parser.parse_args()
    if args.action == "stage":
        stage(args)
    else:
        pack(args)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, subprocess.SubprocessError, zipfile.BadZipFile) as error:
        raise SystemExit(str(error)) from None
