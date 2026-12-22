#!/usr/bin/env python3
"""Hämtar PRoot och dess bibliotek från Termux paketarkiv till app/src/main/jniLibs.

Kräver dpkg-deb. Termux tar bort gamla versioner, så skriptet hämtar den senaste
och kontrollerar paketen mot arkivets kontrollsummor. Uppdatera licenses/README.md om versionen ändras.
"""
import hashlib
import pathlib
import shutil
import subprocess
import tempfile
import urllib.request

ARCHIVE = "https://packages.termux.dev/apt/termux-main/"
TARGET = pathlib.Path(__file__).resolve().parent.parent / "app/src/main/jniLibs"
PLATFORMS = {"aarch64": "arm64-v8a", "arm": "armeabi-v7a", "x86_64": "x86_64"}
FILES = {
    "proot": {"bin/proot": "libproot.so", "libexec/proot/loader": "libproot-loader.so"},
    "libtalloc": {"lib/libtalloc.so.2": "libtalloc.so"},
    "libandroid-shmem": {"lib/libandroid-shmem.so": "libandroid-shmem.so"},
}


def fetch(path):
    with urllib.request.urlopen(ARCHIVE + path, timeout=60) as answer:
        return answer.read()


def packages(platform):
    text = fetch(f"dists/stable/main/binary-{platform}/Packages").decode()
    for block in text.split("\n\n"):
        fields = dict(line.split(": ", 1) for line in block.splitlines() if ": " in line and not line.startswith(" "))
        if fields.get("Package") in FILES:
            yield fields


for platform, folder in PLATFORMS.items():
    out = TARGET / folder
    out.mkdir(parents=True, exist_ok=True)
    for package in packages(platform):
        data = fetch(package["Filename"])
        assert hashlib.sha256(data).hexdigest() == package["SHA256"], "Fel kontrollsumma"
        with tempfile.TemporaryDirectory() as temp:
            deb = pathlib.Path(temp, "paket.deb")
            deb.write_bytes(data)
            subprocess.run(["dpkg-deb", "-x", deb, temp], check=True)
            for source, name in FILES[package["Package"]].items():
                shutil.copyfile(pathlib.Path(temp, "data/data/com.termux/files/usr", source), out / name)
                digest = hashlib.sha256((out / name).read_bytes()).hexdigest()
                print(package["Version"], digest, f"{folder}/{name}")
