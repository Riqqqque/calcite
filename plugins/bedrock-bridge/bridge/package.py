"""Build or verify the Calcite Bedrock plugins. Requires Python 3.11+."""
import argparse
import hashlib
import os
from pathlib import Path
import platform
import re
import shutil
import stat
import subprocess
import sys
import zipfile

from exports import require, validate

SOURCE = Path(__file__).resolve().parent / "src"
CALX = "0.1.0-nightly.202612191518"
GEYSER = "98f598a626cdcee4546077f2fb760676fa109750ec58e87c77c10212e70347c0"
SDK = "30db511e70d3e812ce6702eba01baa098ff41595e40a2895a365242ccd8fe751"
MANIFESTS = {
    "bedrock_identity": "6f1745cd96bbbf7002055bcd36923991c2967249e76e9027fbc64c0c15e0b1f2",
    "bedrock": "f93d833709e8fd061c55d6cd7d37157209619adc9e8026008f37e2ccbb593617",
}
JARS = {
    "bedrock_identity/identity.jar": ("org/calcite/bedrock/Identity", "org/calcite/bedrock/BedrockForms",
                                      "org/calcite/bedrock/WhitelistLookup"),
    "bedrock/bridge.jar": ("org/calcite/bedrock/Bootstrap", "org/calcite/bedrock/BedrockInbox",
                                   "org/calcite/bedrock/PlayerAccess", "org/calcite/bedrock/JavaTarget",
                                   "org/calcite/bedrock/PlayerCounts",
                                   "org/calcite/bedrock/BridgeMenu", "org/calcite/bedrock/HeadCache",
                                   "org/calcite/bedrock/HeadCatalog", "org/calcite/bedrock/LanDiscovery",
                                   "org/calcite/bedrock/HeadObserver", "org/calcite/bedrock/LearnedHeads",
                                   "org/geysermc/geyser/skin/FloodgateSkinUploader"),
}
PREVIEW = "bedrock/geyser.jar"
WINDOWS = sys.platform == "win32"
EXE = ".exe" if WINDOWS else ""
SUFFIX = ".dll" if WINDOWS else ".so"
ARCH = platform.machine().lower()
ARM = ARCH in ("aarch64", "arm64")


def plain(path, directory=False):
    require(path.is_absolute() and ".." not in path.parts, "Use absolute paths without traversal")
    for parent in (*reversed(path.parents), path):
        info = parent.lstat()
        require(not stat.S_ISLNK(info.st_mode) and
                not getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT,
                f"Linked or redirected path for {path.name}")
    require((stat.S_ISDIR if directory else stat.S_ISREG)(info.st_mode), f"Wrong type for {path.name}")
    return info.st_size


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def pin_text(path, expected, limit=256 * 1024):
    require(plain(path) <= limit, f"Oversized {path.name}")
    data = path.read_bytes().replace(b"\r\n", b"\n")
    require(hashlib.sha256(data).hexdigest() == expected, f"Unexpected {path.name}")


def pin_preview(path):
    require(plain(path) == 64_193_493 and digest(path) == GEYSER, "Use the pinned preview JAR")


def fresh(path):
    plain(path.parent, True)
    require(not os.path.lexists(path), f"Choose a new directory for {path.name}")
    require(not path.is_relative_to(Path(__file__).resolve().parent), "Keep outputs outside the source tree")
    require(os.pathsep not in str(path), "A path contains the classpath separator")


def java_sources(roots):
    return [SOURCE / "java" / (Path(root).name + ".java") for root in roots]


def run(cmd, cwd, env, capture=False):
    return subprocess.run(cmd, cwd=cwd, env=env, check=True, timeout=120,
                          stdout=subprocess.PIPE if capture else None, text=True,
                          creationflags=(subprocess.BELOW_NORMAL_PRIORITY_CLASS |
                                         subprocess.CREATE_NO_WINDOW) if WINDOWS else 0)


def inputs(args, env):
    plain(args.calx)
    pin_text(args.sdk / "include/calcite_v1.h", SDK)
    pin_preview(args.geyser)
    os_dir = "win32" if WINDOWS else "linux"
    headers = [args.sdk / "include/calcite_v1.h", args.jdk / "include/jni.h",
               args.jdk / "include" / os_dir / "jni_md.h"]
    for path in headers:
        require(0 < plain(path) < 1024 * 1024, "Missing or oversized build header")
    release = args.jdk / "release"
    require(plain(release) < 128 * 1024, "Invalid JDK release metadata")
    meta = dict(re.findall(r'^([A-Z_]+)="([^"]*)"$', release.read_text("utf8"), re.M))
    require(re.match(r"21(?:\.|$)", meta.get("JAVA_VERSION", "")) and
            meta.get("OS_NAME") == ("Windows" if WINDOWS else "Linux") and
            meta.get("OS_ARCH") in (("aarch64", "arm64") if ARM else ("x86_64", "amd64")),
            "Supply a native JDK 21")
    plain(args.jdk / "bin" / ("javac" + EXE))
    plain(args.jdk / ("bin/server/jvm.dll" if WINDOWS else "lib/server/libjvm.so"))
    for name, expected in MANIFESTS.items():
        folder = SOURCE / name
        pin_text(folder / (name + ".toml"), expected)
        for item in (name + ".calx", "native.c", "calx.toml"):
            require(0 < plain(folder / item) < 256 * 1024, f"Bad {item}")
        code = (folder / "native.c").read_bytes()
        require(b"bridge_on_call(" in code and b"#define STATUS(" not in code and
                b"status.txt" not in code, f"Expected clean bound sources for {name}")
    for roots in JARS.values():
        for source in java_sources(roots):
            require(0 < plain(source) < 256 * 1024, f"Bad {source.name}")
    version = run([args.calx, "--version"], SOURCE, env, capture=True).stdout.split()
    require(version[:2] == ["calx", CALX], "Use the matching Calx " + CALX)
    print(f"Using Calx {CALX} and JDK {meta['JAVA_VERSION']} on {meta['OS_NAME']}. Inputs checked.", flush=True)
    return headers


def build_native(args, name, headers, env):
    source = SOURCE / name
    work = args.work / name
    work.mkdir()
    include = work / "include"
    include.mkdir()
    for header in headers:
        shutil.copyfile(header, include / header.name)
    for item in (name + ".calx", "native.c", "calx.toml"):
        shutil.copyfile(source / item, work / item)
    print("Building", name, flush=True)
    run([args.calx, "check", name + ".calx"], work, env)
    target = work / (name + SUFFIX)
    run([args.calx, "build", "--plugin", "--plugin-interrupt", "--release", "--allow-unsafe",
         name + ".calx", "-o", target], work, env)
    verify_native(target, name)
    return target


def build_java(args, root, env):
    library = root / PREVIEW
    shutil.copyfile(args.geyser, library)
    pin_preview(library)
    classes = args.work / "classes"
    classes.mkdir()
    sources = sorted(file for roots in JARS.values() for file in java_sources(roots))
    run([args.jdk / "bin" / ("javac" + EXE), "-J-Xmx320m", "-J-XX:ActiveProcessorCount=2",
         "-proc:none", "-implicit:none", "--release", "21", "-encoding", "UTF-8", "-d", classes,
         "--class-path", library, *sources], args.work, env)
    # Identity calls the shared chat reader, but the Java-only runtime must contain
    # no identity classes. Put each top-level class and its nested types in one JAR.
    entries = {item.relative_to(classes).as_posix(): item for item in sorted(classes.rglob("*.class"))}
    for path, roots in JARS.items():
        output = root / path
        with zipfile.ZipFile(output, "x") as jar:
            for name in list(entries):
                if name.removesuffix(".class").split("$", 1)[0] not in roots:
                    continue
                item = entries.pop(name)
                require(plain(item) <= 2 << 20, "Oversized class")
                jar.writestr(zipfile.ZipInfo(name), item.read_bytes(), compress_type=zipfile.ZIP_DEFLATED)
        verify_java(output, roots)
    require(not entries, "Unexpected compiled class")


def verify_native(path, name):
    require(64 <= plain(path) <= 16 << 20, f"Invalid {name} native library size")
    validate(path.read_bytes(), name, WINDOWS, ARM)


def verify_java(path, roots):
    require(plain(path) <= 4 << 20, "Oversized adapter")
    with zipfile.ZipFile(path) as jar:
        names = set()
        entries = jar.infolist()
        require(len(entries) <= 128 and sum(e.file_size for e in entries) <= 4 << 20, "Oversized adapter contents")
        for entry in entries:
            name = entry.filename
            require(name not in names and not entry.flag_bits & 1 and not stat.S_ISLNK(entry.external_attr >> 16) and
                    any(re.fullmatch(re.escape(r) + r"(?:\$[A-Za-z0-9_$]+)?\.class", name) for r in roots),
                    "Unexpected adapter payload")
            names.add(name)
            data = jar.read(entry)
            require(data[:8] == b"\xca\xfe\xba\xbe\0\0\0A" and b"lifecycle.txt" not in data,
                    "Expected a production Java 21 class")
            if name == "org/calcite/bedrock/Bootstrap.class":
                require(b"CALCITE_BEDROCK_PORT" in data and b"(I)V" in data and b"BedrockInbox" in data,
                        "Expected the port-aware Bedrock bootstrap")
                require(b"stopRequested" in data and b"checkStartup" in data, "Missing Java startup cancellation check")
                require(b"REGISTRY_READS" in data and b"getResourceOrNull" in data,
                        "Missing registry cancellation support")
            if name == "org/calcite/bedrock/Bootstrap$BridgeLog.class":
                require(b"geyser.auth.floodgate.bad_key" in data, "Missing identity startup guard")
            if name == "org/calcite/bedrock/Identity.class":
                require(b"closeTransport" in data and b"BedrockInbox" in data,
                        "Expected matching identity lifecycle and inbox support")
                require(all(x in data for x in (b"createStartupKey", b"validStartupKey", b"closeStartupKey",
                                                  b"/proc/self/fd/")), "Missing anonymous identity file support")
        require(all(root + ".class" in names for root in roots), "Missing adapter entry class")
        if "org/calcite/bedrock/Bootstrap" in roots:
            require("org/calcite/bedrock/Bootstrap$BridgeLog.class" in names, "Missing bridge logger")


def checksums(root):
    plain(root, True)
    files = {name + ext for name in MANIFESTS for ext in (SUFFIX, ".toml")} | set(JARS) | {PREVIEW}
    require({entry.name for entry in root.iterdir()} == set(MANIFESTS) | {f for f in files if "/" not in f},
            "Unexpected or missing native plugin file")
    for name, expected in MANIFESTS.items():
        folder = root / name
        plain(folder, True)
        require({entry.name for entry in folder.iterdir()} ==
                {f.split("/")[1] for f in files if f.startswith(name + "/")}, f"Unexpected files in {name}")
        pin_text(root / (name + ".toml"), expected)
        verify_native(root / (name + SUFFIX), name)
    pin_preview(root / PREVIEW)
    for path, roots in JARS.items():
        verify_java(root / path, roots)
    return "".join(f"{digest(root / name)}  plugins/{name}\n" for name in sorted(files)).encode("ascii")


def verify(output):
    plain(output, True)
    require({entry.name for entry in output.iterdir()} == {"plugins", "SHA256SUMS"},
            "Verify a pristine build output before starting the server")
    sums = output / "SHA256SUMS"
    require(plain(sums) <= 2048 and sums.read_bytes() == checksums(output / "plugins"),
            "Checksums failed")
    print("Verified seven files, native exports, Java adapters and SHA256SUMS.")


def build(args, headers, env):
    require(args.work != args.output, "Choose different scratch and package directories")
    fresh(args.work)
    fresh(args.output)
    args.work.mkdir(mode=0o700)
    cache = args.work / "cache"
    cache.mkdir()
    env.update(CALX_CACHE=str(cache), CALX_CACHE_MB="512", CALX_LTO="0", CALX_LTO_JOBS="1")
    built = {n: build_native(args, n, headers, env) for n in MANIFESTS}
    args.output.mkdir(mode=0o700)
    pending = args.output / ".pending"
    pending.mkdir()
    for name, artifact in built.items():
        (pending / name).mkdir()
        shutil.copyfile(artifact, pending / artifact.name)
        sidecar = name + ".toml"
        shutil.copyfile(SOURCE / name / sidecar, pending / sidecar)
    build_java(args, pending, env)
    with (args.output / "SHA256SUMS").open("xb") as stream:
        stream.write(checksums(pending))
    pending.rename(args.output / "plugins")
    verify(args.output)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    check = commands.add_parser("check", help="Validate inputs without compiling")
    compile_pair = commands.add_parser("build", help="Build both plugins in new directories")
    inspect = commands.add_parser("verify", help="Verify an untouched build on the target platform")
    for command in (check, compile_pair):
        for key, label in (("calx", "Calx executable"), ("sdk", "Calcite plugins/sdk"),
                           ("jdk", "JDK 21 directory"), ("geyser", "Pinned preview JAR")):
            command.add_argument("--" + key, type=Path, required=True, help=label)
    compile_pair.add_argument("--work", type=Path, required=True, help="New build scratch directory")
    for command in (compile_pair, inspect):
        command.add_argument("--output", type=Path, required=True, help="Private package directory")
    args = parser.parse_args()
    require((WINDOWS or sys.platform == "linux") and ARCH in ("amd64", "x86_64", "aarch64", "arm64"),
            "Expected a native 64-bit Windows or Linux build host")
    if args.command == "verify":
        verify(args.output)
        return
    env = {k: v for k, v in os.environ.items() if k not in (
        "_JAVA_OPTIONS", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "JDK_JAVAC_OPTIONS", "CLASSPATH")}
    env.update(CALX_NO_UPDATE_CHECK="1", CALX_CHECK_THREADS="1", NUMBER_OF_PROCESSORS="2")
    headers = inputs(args, env)
    if args.command == "build":
        build(args, headers, env)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, subprocess.SubprocessError, zipfile.BadZipFile) as exc:
        sys.exit("Packaging failed. " + str(exc))
