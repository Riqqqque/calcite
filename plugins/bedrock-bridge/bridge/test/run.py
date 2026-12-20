"""Offline identity and chat tests for the embedded protocol 779 translator."""

import argparse
import hashlib
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import zipfile


ROOT = Path(__file__).resolve().parent
SOURCE = ROOT.parent / "src" / "java"
GEYSER = "98f598a626cdcee4546077f2fb760676fa109750ec58e87c77c10212e70347c0"
VM = [
    "-Xms16m", "-Xmx128m", "-Xss512k", "-XX:MaxMetaspaceSize=80m",
    "-XX:MaxDirectMemorySize=16m", "-XX:ReservedCodeCacheSize=18m",
    "-XX:ActiveProcessorCount=1", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1",
    "-XX:-UsePerfData",
]


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def verify_classes(jar, compiled):
    # Packaging on another OS can change ZIP metadata. Compare every entry
    # with the output of this checkout's production-only compilation.
    expected = {file.relative_to(compiled).as_posix(): file for file in compiled.rglob("*.class")}
    if not expected or jar.stat().st_size > 4 << 20:
        raise SystemExit("Empty adapter build or oversized adapter JAR")
    with zipfile.ZipFile(jar) as archive:
        names = archive.namelist()
        if len(names) != len(expected) or set(names) != expected.keys():
            raise SystemExit("Unexpected, missing or duplicate adapter JAR entries")
        for name, file in expected.items():
            if archive.getinfo(name).file_size != file.stat().st_size or archive.read(name) != file.read_bytes():
                raise SystemExit(f"Packaged class differs from this build: {name}")
    print(f"Verified {len(expected)} adapter classes. SHA-256 {digest(jar)}", flush=True)


def classpath(*paths):
    return os.pathsep.join(map(str, paths))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jdk", type=Path, required=True, help="JDK 21 home")
    parser.add_argument("--geyser", type=Path, required=True, help="Pinned Geyser preview JAR")
    parser.add_argument("--identity", type=Path, help="Verify and run this packaged identity JAR")
    parser.add_argument("--bridge", type=Path, help="Verify and run this packaged bridge JAR")
    args = parser.parse_args()
    if sys.version_info < (3, 11):
        parser.error("Python 3.11 or newer is required")
    jdk = args.jdk.resolve(strict=True)
    release = (jdk / "release").read_text(encoding="utf8").splitlines()
    if not any(line == 'JAVA_VERSION="21"' or line.startswith('JAVA_VERSION="21.') for line in release):
        parser.error("Use JDK 21")
    geyser = args.geyser.resolve(strict=True)
    if digest(geyser) != GEYSER:
        parser.error("Geyser preview SHA-256 mismatch")

    with tempfile.TemporaryDirectory(prefix="bridge-test-") as directory:
        work = Path(directory)
        env = {k: v for k, v in os.environ.items()
               if k.upper() in {"SYSTEMROOT", "WINDIR", "SYSTEMDRIVE", "LANG", "LC_ALL", "LC_CTYPE"}}
        env.update(TMP=directory, TEMP=directory, TMPDIR=directory, HOME=directory)
        flags = 0
        if os.name == "nt":
            flags = subprocess.CREATE_NO_WINDOW | subprocess.BELOW_NORMAL_PRIORITY_CLASS
        vm = [*VM, "-Djava.io.tmpdir=" + directory, "-Duser.home=" + directory]

        def run(tool, *options):
            command = jdk / "bin" / (tool + ".exe" if os.name == "nt" else tool)
            subprocess.run([command, *options], cwd=work, env=env, stdin=subprocess.DEVNULL,
                           creationflags=flags, check=True, timeout=45)

        def compile_java(output, cp, sources):
            output.mkdir()
            run("javac", *("-J" + option for option in vm), "--release", "21", "-proc:none",
                "-implicit:none", "-encoding", "UTF-8", "-d", output, "-cp", cp, *sources)

        all_classes, adapter, bridge = work / "classes", work / "identity", work / "bridge"
        compile_java(all_classes, geyser, sorted(file for file in SOURCE.glob("*.java") if file.name != "Bundle.java"))
        for source in sorted(all_classes.rglob("*.class")):
            group = source.stem.split("$", 1)[0]
            dest = adapter if group in {"Identity", "BedrockForms", "WhitelistLookup"} else bridge
            target = dest / source.relative_to(all_classes)
            target.parent.mkdir(parents=True, exist_ok=True)
            source.rename(target)
        if args.identity:
            packaged = args.identity.resolve(strict=True)
            verify_classes(packaged, adapter)
            adapter = packaged
        if args.bridge:
            packaged = args.bridge.resolve(strict=True)
            verify_classes(packaged, bridge)
            bridge = packaged

        fixtures, tests, modes = work / "fixtures", work / "tests", work / "modes"
        compile_java(fixtures, geyser, sorted((ROOT / "fixtures").glob("*.java")))
        compile_java(tests, classpath(fixtures, adapter, bridge, geyser), sorted((ROOT / "java").glob("*.java")))
        standalone = sorted((ROOT / "bridge").glob("*.java"))
        compile_java(modes, classpath(bridge, geyser), standalone)
        (work / "host-map").write_text("192.168.255.56 play.example.test\n10.255.252.20 play.example.test\n"
                                      "203.0.113.57 reserved.example.test\n"
                                      "127.0.0.1 localhost\n::1 v6.example.test\n127.0.0.1 loop.example.test\n",
                                      encoding="ascii")
        vm.append("-Djdk.net.hosts.file=host-map")

        def suite(name, cp, *arguments):
            run("java", *vm, "-Dio.netty.allocator.type=unpooled", "-Dio.netty.transport.noNative=true",
                "-cp", cp, "org.calcite.bedrock." + name, *arguments)

        for file in standalone:
            suite(file.stem, classpath(bridge, geyser, modes))
        suite("JavaChatTest", classpath(fixtures, bridge, geyser, tests), bridge)
        real = classpath(bridge, adapter, geyser, tests)
        suite("BedrockInboxTest", real)
        suite("RelayTest", real)
        suite("WhitelistTest", real)
        isolated = classpath(fixtures, bridge, adapter, geyser, tests)
        suite("DeliveryTest", isolated, bridge)
        suite("LoginTest", isolated)


if __name__ == "__main__":
    try:
        main()
    except subprocess.CalledProcessError as error:
        sys.exit(f"Java check exited with status {error.returncode}")
    except subprocess.TimeoutExpired:
        sys.exit("Java check exceeded the time limit")
    except (OSError, zipfile.BadZipFile) as error:
        sys.exit(str(error))
