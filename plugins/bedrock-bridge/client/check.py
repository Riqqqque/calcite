"""Build both caller formats using the matching Calcite SDK and run offline ABI tests."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
from test.cases import c_header, command_spec, vectors

HERE = Path(__file__).resolve().parent
SDK = json.loads((HERE / "sdk.json").read_bytes())
DECLARATION = "f639fcac3bbab286a6415a22d4d1e4801b5839c811b69bfc6ce857b8f974e199"
CALX = "0.1.0-nightly.202612191518"
EXT = ".dll" if os.name == "nt" else ".so"
SIDE = "bedclient.toml"


def checked_source(path, expected=None):
    if path.is_symlink() or not path.is_file() or path.stat().st_size > 512 * 1024:
        raise ValueError("Expected regular source file " + path.name)
    data = path.read_bytes().replace(b"\r\n", b"\n")
    if expected and hashlib.sha256(data).hexdigest() != expected:
        raise ValueError("Mismatched input " + path.name)
    return data


def run(command, cwd, env, timeout=90):
    flags = subprocess.BELOW_NORMAL_PRIORITY_CLASS | subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0
    result = subprocess.run(command, cwd=cwd, env=env, timeout=timeout, capture_output=True,
                            stdin=subprocess.DEVNULL, creationflags=flags)
    if result.returncode:
        print((result.stdout + result.stderr).decode("utf8", "replace")[-2800:])
        raise SystemExit(f"{Path(command[0]).name} failed ({result.returncode})")
    return result.stdout.decode("utf8", "replace")


def build(opts, work):
    calx = opts.calx.resolve(strict=True)
    sdk = opts.sdk.resolve(strict=True)
    env = dict(os.environ)
    for key in ("CALX_CC", "REAL_CALX_CC", "NODE_OPTIONS", "NODE_PATH"):
        env.pop(key, None)
    env.update(CALX=str(calx), CALX_NO_UPDATE_CHECK="1", CALX_CACHE=str(work / "cache"), CALX_CACHE_MB="160",
               CALX_LTO="0", CALX_CHECK_THREADS="1", CALX_LTO_JOBS="1", NUMBER_OF_PROCESSORS="1",
               RAYON_NUM_THREADS="1", TMPDIR=str(work), TMP=str(work), TEMP=str(work))
    if opts.wasm_bin:
        env["PATH"] = str(opts.wasm_bin.resolve(strict=True)) + os.pathsep + env["PATH"]
    (work / "cache").mkdir()
    if run([calx, "--version"], work, env).split()[:2] != ["calx", CALX]:
        raise ValueError("Expected Calx " + CALX)
    for name, pin in SDK.items():
        target = work / "sdk" / name
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(checked_source(sdk / name, pin))
    plugin = work / "bedclient"
    plugin.mkdir()
    for file in ("bedclient.calx", "bedclient.toml", "calx.toml", "bedrock_session.calx"):
        pin = DECLARATION if file == "bedrock_session.calx" else None
        (plugin / file).write_bytes(checked_source(HERE / "src/bedclient" / file, pin))
    run([calx, "check", "bedclient.calx"], plugin, env)
    native, wasm = work / ("bedclient" + EXT), work / "bedclient.wasm"
    for path, flags in ((native, ["--plugin", "--plugin-interrupt"]), (wasm, ["--target", "wasm32"])):
        run([calx, "build", *flags, "--release", "--safe-only", "bedclient.calx", "-o", path], plugin, env)
        print("Built", path.name, path.stat().st_size, "bytes", flush=True)
    return env, native, wasm


def regular(path, directory=False):
    if path.absolute() != path.resolve() or path.is_symlink() or not (path.is_dir() if directory else path.is_file()):
        raise ValueError("Missing or linked package entry")


def checksums(plugins, guest):
    regular(plugins, True)
    if {p.name for p in plugins.iterdir()} != {SIDE, guest}:
        raise ValueError("Expected the manifest and exactly one binary")
    sums = []
    for name in sorted((SIDE, guest)):
        path = plugins / name
        regular(path)
        if not 0 < path.stat().st_size <= 16 << 20:
            raise ValueError("Unexpected package size")
        data = path.read_bytes()
        if name == SIDE:
            if data != checked_source(HERE / "src/bedclient" / SIDE):
                raise ValueError("Wrong bedclient manifest")
        else:
            magic = b"\0asm\x01\0\0\0" if name.endswith(".wasm") else (b"MZ" if name.endswith(".dll") else b"\x7fELF\x02")
            if not data.startswith(magic) or not all(fn in data for fn in (
                b"calcite_v1_on_call", b"calcite_v1_on_load", b"calcite_v1_on_unload", b"calcite_v1_plugin_abi"
            )):
                raise ValueError("Wrong plugin format")
            for pattern in {str(Path.home()), Path.home().as_posix()}:
                if len(pattern) > 3 and any(pattern.lower().encode(enc) in data.lower() for enc in ("utf8", "utf-16le")):
                    raise ValueError("Use a neutral build directory and compiler before packaging")
        sums.append(f"{hashlib.sha256(data).hexdigest()}  plugins/{name}\n")
    return "".join(sums).encode("ascii")


def verify(root):
    regular(root, True)
    if {p.name for p in root.iterdir()} != {"native", "wasm"}:
        raise ValueError("Expected native and wasm packages")
    for kind in ("native", "wasm"):
        base = root / kind
        regular(base, True)
        if {p.name for p in base.iterdir()} != {"plugins", "SHA256SUMS"}:
            raise ValueError("Unexpected package contents")
        plugins = base / "plugins"
        regular(plugins, True)
        guest = "bedclient.wasm"
        if kind == "native":
            guest = "bedclient.dll" if (plugins / "bedclient.dll").is_file() else "bedclient.so"
        sums = base / "SHA256SUMS"
        regular(sums)
        if sums.stat().st_size > 512 or sums.read_bytes() != checksums(plugins, guest):
            raise ValueError("Package digest mismatch")
    print("Verified package structure, manifests and SHA256SUMS.")


def package(output, native, wasm):
    output = output.absolute()
    regular(output.parent, True)
    if output.exists() or output.is_symlink():
        raise ValueError("Output must be a new directory")
    with tempfile.TemporaryDirectory(prefix="package-", dir=output.parent) as scratch:
        root = Path(scratch) / "candidate"
        for kind, binary in (("native", native), ("wasm", wasm)):
            plugins = root / kind / "plugins"
            plugins.mkdir(parents=True)
            shutil.copyfile(binary.parent / "bedclient" / SIDE, plugins / SIDE)
            shutil.copyfile(binary, plugins / binary.name)
            (plugins.parent / "SHA256SUMS").write_bytes(checksums(plugins, binary.name))
        verify(root)
        root.rename(output)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--calx", type=Path)
    parser.add_argument("--sdk", type=Path)
    parser.add_argument("--wasm-bin", type=Path)
    parser.add_argument("--work-parent", type=Path, default=HERE,
                        help="Existing directory for an isolated temporary build and test workspace")
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--output", type=Path, help="Stage the exact tested native and Wasm plugins in a new directory")
    group.add_argument("--verify", type=Path, help="Check an existing two-format output without executing it")
    opts = parser.parse_args()
    if opts.verify:
        verify(opts.verify)
        return
    if not opts.sdk or not opts.calx:
        parser.error("The tests require --calx and --sdk")
    parent = opts.work_parent.absolute()
    regular(parent, True)
    with tempfile.TemporaryDirectory(prefix="trial-", dir=parent) as scratch:
        work = Path(scratch)
        env, native, wasm = build(opts, work)
        rows = vectors()
        spec = dict(spec=command_spec().hex(), rows=rows)
        (work / "cases.json").write_text(json.dumps(spec), encoding="ascii")
        output = run(["node", "--max-old-space-size=64", HERE / "test/wasm.cjs"], work, env)
        if output.strip() != f"{len(rows)} Wasm caller cases passed":
            raise ValueError("Unexpected Wasm result")
        print(output.strip(), flush=True)
        host = work / "test"
        host.mkdir()
        for name in ("host.calx", "host.c", "calx.toml"):
            shutil.copyfile(HERE / "test" / name, host / name)
        (host / "cases.h").write_text(c_header(rows), encoding="ascii")
        env["TEST_GUEST"] = str(native)
        output = run([opts.calx.resolve(), "run", "host.calx"], host, env)
        if output.strip() != f"{len(rows)} native caller cases passed":
            raise ValueError("Unexpected native result")
        print(output.strip(), flush=True)
        if opts.output:
            package(opts.output, native, wasm)


if __name__ == "__main__":
    main()
