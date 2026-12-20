"""Build a fresh Calcite server folder with the two Bedrock plugins. Python 3.11+."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile


HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
BRIDGE = HERE / "bridge"
SDK = ROOT / "plugins/sdk"
EXE = "calcite.exe" if sys.platform == "win32" else "calcite"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--calx", type=Path, required=True, help="Path to the matching Calx executable")
    parser.add_argument("--jdk", type=Path, required=True, help="JDK 21 root")
    parser.add_argument("--geyser", type=Path, required=True, help="Verified Geyser-Standalone.jar")
    parser.add_argument("--output", type=Path, required=True, help="New server directory, outside the checkout")
    parser.add_argument("--menu", action="store_true", help="Include the optional /bedmenu example")
    args = parser.parse_args()
    if sys.version_info < (3, 11):
        parser.error("Use Python 3.11 or newer")
    out = args.output.absolute()
    if os.path.lexists(out) or not out.parent.is_dir() or out != out.resolve() or out.is_relative_to(ROOT):
        parser.error("Choose a new directory under an existing, unlinked parent outside the checkout")
    calx = args.calx.resolve(strict=True)
    jdk = args.jdk.resolve(strict=True)
    geyser = args.geyser.resolve(strict=True)
    env = {k: v for k, v in os.environ.items()
           if k.upper() not in {"CLASSPATH", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "JDK_JAVAC_OPTIONS"}}
    env.update(CALX=str(calx), CALX_CHECK_THREADS="1", CALX_LTO="0", CALX_LTO_JOBS="1", CALX_NO_UPDATE_CHECK="1")
    flags = subprocess.BELOW_NORMAL_PRIORITY_CLASS if sys.platform == "win32" else 0

    def run(*cmd, cwd=BRIDGE):
        subprocess.run(cmd, cwd=cwd, env=env, check=True, stdin=subprocess.DEVNULL, creationflags=flags)

    python = [sys.executable, "-B"]
    pair = [*python, "package.py"]
    common = ["--calx", calx, "--sdk", SDK]
    inputs = [*common, "--jdk", jdk, "--geyser", geyser]
    run(*pair, "check", *inputs)
    with tempfile.TemporaryDirectory(prefix="bedrock-build-", dir=out.parent) as scratch:
        temp = Path(scratch)
        staged = temp / "server"
        staged.mkdir(mode=0o700)
        env.update(CALX_CACHE=str(temp / "cache"), CALX_CACHE_MB="1600")
        (temp / "cache").mkdir()
        run(*pair, "build", *inputs, "--work", temp / "objects", "--output", temp / "pair")
        run(*pair, "verify", "--output", temp / "pair")
        plugins = staged / "plugins"
        (temp / "pair/plugins").rename(plugins)
        run(*python, "-I", "test/run.py", "--jdk", jdk, "--geyser", geyser,
            "--identity", plugins / "bedrock_identity/identity.jar")
        trusted = ["bedrock", "bedrock_identity"]
        if args.menu:
            run(*python, "menu.py", "build", *common, "--work", temp / "menu-objects", "--output", temp / "menu")
            run(*python, "menu.py", "verify", "--output", temp / "menu")
            for item in (temp / "menu/plugins").iterdir():
                item.rename(plugins / item.name)
            trusted.append("bedrock_menu")
        run(calx, "build", "--release", "src/calcite.calx", "-o", staged / EXE, cwd=ROOT)
        template = (HERE / "config/calcite.properties").read_text(encoding="utf-8")
        (staged / "calcite.properties").write_text(
            template.replace("@TRUSTED@", ",".join(trusted)), encoding="utf-8", newline="\n")
        shutil.copyfile(HERE / "config/server.properties", staged / "server.properties")
        # The development world is private even on a new public-by-default release.
        (plugins / "bedrock/config.toml").write_text('access = "local"\n', encoding="utf-8", newline="\n")
        with (staged / "SHA256SUMS").open("x", encoding="ascii", newline="\n") as index:
            for path in sorted([staged / EXE, *plugins.rglob("*")]):
                if not path.is_file():
                    continue
                with path.open("rb") as stream:
                    digest = hashlib.file_digest(stream, "sha256").hexdigest()
                index.write(f"{digest}  {path.relative_to(staged).as_posix()}\n")
        # Creating the directory exclusively keeps an existing installation intact.
        out.mkdir(mode=0o700)
        for path in staged.iterdir():
            path.rename(out / path.name)
    print(f"Created {out}. No server has been started. Follow the first-start instructions in README.md.")


if __name__ == "__main__":
    try:
        main()
    except (OSError, subprocess.CalledProcessError) as exc:
        sys.exit("Build failed. " + str(exc))
