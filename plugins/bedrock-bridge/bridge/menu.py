"""Build or check the optional /bedmenu example beside the Bedrock plugins."""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

from exports import require, validate
from package import ARM, CALX, SOURCE, SUFFIX, WINDOWS, digest, fresh, pin_text, plain, run

MENU = "bedrock_menu"
SIDE = MENU + ".toml"
LIB = MENU + SUFFIX
PINS = json.loads((SOURCE.parent / "menu-inputs.json").read_text(encoding="ascii"))


def checksums(root):
    plain(root, True)
    require({f.name for f in root.iterdir()} == {SIDE, LIB}, "Expected just two menu files")
    pin_text(root / SIDE, PINS[MENU][SIDE])
    require(0 < plain(root / LIB) < 16 * 1024 * 1024, "Invalid menu library")
    validate((root / LIB).read_bytes(), MENU, WINDOWS, ARM)
    return "".join(f"{digest(root / name)}  plugins/{name}\n" for name in sorted((SIDE, LIB))).encode("ascii")


def verify(folder):
    plain(folder, True)
    require({f.name for f in folder.iterdir()} == {"plugins", "SHA256SUMS"}, "Use a pristine menu package")
    sums = folder / "SHA256SUMS"
    require(plain(sums) < 512 and sums.read_bytes() == checksums(folder / "plugins"), "Checksums failed")
    print("Verified menu exports, manifest and SHA256SUMS.")


def build(args):
    plain(args.calx)
    fresh(args.work)
    fresh(args.output)
    require(args.work != args.output, "Use distinct directories")
    env = dict(os.environ, CALX_NO_UPDATE_CHECK="1", CALX_CHECK_THREADS="1", NUMBER_OF_PROCESSORS="2",
               CALX_CACHE=str(args.work / "cache"), CALX_CACHE_MB="256", CALX_LTO="0", CALX_LTO_JOBS="1")
    version = run([args.calx, "--version"], SOURCE, env, capture=True).stdout.split()
    require(version[:2] == ["calx", CALX], "Use the matching Calx " + CALX)
    args.work.mkdir(mode=0o700)
    (args.work / "cache").mkdir()
    for group, source in (("sdk", args.sdk), (MENU, SOURCE / MENU)):
        for name, expected in PINS[group].items():
            pin_text(source / name, expected, limit=512 * 1024)
            target = args.work / group / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source / name, target)
    here = args.work / MENU
    run([args.calx, "check", MENU + ".calx"], here, env)
    run([args.calx, "build", "--plugin", "--plugin-interrupt", "--release", "--safe-only", MENU + ".calx",
         "-o", here / LIB], here, env)
    args.output.mkdir(mode=0o700)
    pending = args.output / ".pending"
    pending.mkdir()
    for name in (SIDE, LIB):
        shutil.copyfile(here / name, pending / name)
    with (args.output / "SHA256SUMS").open("xb") as stream:
        stream.write(checksums(pending))
    pending.rename(args.output / "plugins")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    compile_menu = commands.add_parser("build")
    for item in ("calx", "sdk", "work"):
        compile_menu.add_argument("--" + item, type=Path, required=True)
    for command in (compile_menu, commands.add_parser("verify")):
        command.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if args.action == "build":
        build(args)
    verify(args.output)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, subprocess.SubprocessError) as exc:
        sys.exit("Menu packaging failed. " + str(exc))
