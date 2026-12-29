#!/usr/bin/env python3
"""Test and build the disk package, and optionally a signed marketplace package."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import tomllib
import zipfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
DIST = ROOT / "dist"
MANIFEST = tomllib.loads((HERE / "plugin.toml").read_text(encoding="utf-8"))
PLUGIN = MANIFEST["id"]
VERSION = MANIFEST["version"]
PUBLISHER = PLUGIN.split(".", 1)[0]
STEM = f"{PLUGIN}-{VERSION}"
REPO = "https://github.com/usongon/code-diff-inbox"
FILES = {
    "plugin.toml", "LICENSE", "README.md", "icon.svg", "icon-dark.svg",
    "settings.schema.json", "locales/zh-CN.json", "dist/plugin.wasm",
    "web/inbox.css", "web/inbox.html", "web/inbox.js",
}


def run(*args, env=None):
    subprocess.run(args, cwd=HERE, env=env, check=True)


def verify_sources():
    crate = tomllib.loads((HERE / "Cargo.toml").read_text(encoding="utf-8"))
    if crate["package"]["version"] != VERSION:
        raise ValueError("Cargo.toml and plugin.toml versions differ")
    icons = ROOT / "src/main/resources/META-INF"
    for name, original in [
        ("LICENSE", ROOT / "LICENSE"),
        ("icon.svg", icons / "pluginIcon.svg"),
        ("icon-dark.svg", icons / "pluginIcon_dark.svg"),
    ]:
        if (HERE / name).read_bytes() != original.read_bytes():
            raise ValueError(f"Update openidea/{name} to match {original.name}")


def build(tool):
    run("cargo", "test", "--locked")
    # Remove local build paths from Rust's panic locations. Cargo accepts the
    # unit separator between flags even when a path itself contains spaces.
    home = Path.home()
    sysroot = subprocess.check_output(["rustc", "--print", "sysroot"], text=True).strip()
    remap = [
        (home, "/home/build"), (os.environ.get("CARGO_HOME", home / ".cargo"), "/cargo"),
        (HERE, "/inbox"), (sysroot, "/rust"),
    ]
    flags = [f"--remap-path-prefix={source}={target}" for source, target in remap]
    env = dict(os.environ, CARGO_ENCODED_RUSTFLAGS="\x1f".join(flags))
    target = HERE / "target"
    run("cargo", "build", "--release", "--locked", "--target", "wasm32-wasip2",
        "--target-dir", target, env=env)
    wasm = HERE / MANIFEST["wasm"]
    wasm.parent.mkdir(exist_ok=True)
    shutil.copyfile(target / "wasm32-wasip2/release/code_diff_inbox.wasm", wasm)
    if len(str(home)) > 3 and os.fsencode(home) in wasm.read_bytes():
        raise ValueError("Local home path present in Wasm")
    run(tool, "check", HERE)


def package(tool, folder, key=None):
    folder.mkdir()
    file = folder / (f"{STEM}.oiplugin" if key else f"{STEM}-local.oiplugin")
    signing = ["--key", key, "--publisher", PUBLISHER] if key else []
    run(tool, "pack", HERE, "--out", file, *signing)
    run(tool, "check", file)
    with zipfile.ZipFile(file) as archive:
        expected = FILES | ({"SIGNATURE.json"} if key else set())
        if set(archive.namelist()) != expected or len(archive.namelist()) != len(expected):
            raise ValueError("Unexpected package contents")
        for name in FILES:
            if archive.read(name) != (HERE / name).read_bytes():
                raise ValueError(f"Package differs from source for {name}")
    if key:
        # Indexing verifies the signature against the designated publisher.
        run(tool, "index", folder, *signing, "--name", "usong")
        index = json.loads((folder / "index.json").read_text(encoding="utf-8"))
        if [p["id"] for p in index["plugins"]] != [PLUGIN]:
            raise ValueError("Signed plugin is missing from the local index")
    return file


def host_test(file, signed):
    env = dict(os.environ, INBOX_PACKAGE=str(file))
    env.pop("INBOX_INDEX", None)
    if signed:
        env["INBOX_INDEX"] = str(file.parent / "index.json")
    run("cargo", "test", "--locked", "--manifest-path", "tests/host/Cargo.toml", env=env)


def write_entry(file, digest):
    """Produce first-submission templates. Preserve prior entries on updates."""
    with zipfile.ZipFile(file) as archive:
        public = json.loads(archive.read("SIGNATURE.json"))["key"]
    registry = DIST / "openidea-registry"
    for subdir in ("publishers", "plugins"):
        (registry / subdir).mkdir(parents=True, exist_ok=True)
    (registry / "publishers" / f"{PUBLISHER}.toml").write_text(
        f'name = "usong"\nowners = ["{PUBLISHER}"]\nkeys = ["{public}"]\nrevoked-keys = []\n',
        encoding="utf-8",
    )
    (registry / "plugins" / f"{PLUGIN}.toml").write_text(
        f'repository = "{REPO}"\n\n[[versions]]\nversion = "{VERSION}"\n'
        f'package = "{REPO}/releases/download/openidea-v{VERSION}/{file.name}"\n'
        f'sha256 = "{digest}"\n', encoding="utf-8",
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tool", default="openidea-plugin", help="Path to the official plugin CLI")
    parser.add_argument("--key", type=Path, help="Also sign with this publisher key outside the repo")
    parser.add_argument("--host-test", action="store_true", help="Install each build in a disposable host")
    args = parser.parse_args()
    tool = shutil.which(args.tool)
    if not tool:
        parser.error("Install openidea-plugin or supply --tool")
    tool = Path(tool).resolve()
    key = args.key.expanduser().resolve(strict=True) if args.key else None
    if key and key.is_relative_to(ROOT):
        parser.error("Keep the signing key outside the repository")
    verify_sources()
    build(tool)
    DIST.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=DIST) as tmp:
        unsigned = package(tool, Path(tmp) / "local")
        files = [unsigned]
        if key:
            files.append(package(tool, Path(tmp) / "market", key))
        if args.host_test:
            for file in files:
                host_test(file, file != unsigned)
        for file in files:
            digest = hashlib.sha256(file.read_bytes()).hexdigest()
            if file != unsigned:
                write_entry(file, digest)
            line = f"{digest}  {file.name}\n"
            file.replace(DIST / file.name)
            (DIST / f"{file.name}.sha256").write_text(line, encoding="utf-8")
            print(line, end="")


if __name__ == "__main__":
    main()
