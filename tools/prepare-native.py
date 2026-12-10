#!/usr/bin/env python3
"""Verify and unpack the pinned Android runtime artifacts."""
from hashlib import sha256
from io import BytesIO
import lzma
from pathlib import Path
import tarfile
from urllib.request import urlopen

root = Path(__file__).resolve().parent.parent / "native-deps"
ghostty = root / "ghostty"
libraries = root / "jniLibs" / "arm64-v8a"
notices = root / "notices"
distro_assets = root / "distro-assets"
phonon = root / "phonon25"
cactus = root / "cactus"
for folder in (ghostty, libraries, notices, distro_assets):
    folder.mkdir(parents=True, exist_ok=True)

def download(url, digest):
    with urlopen(url, timeout=45) as response:
        data = response.read()
    if sha256(data).hexdigest() != digest:
        raise ValueError(f"Checksum mismatch for {url}")
    return data

def all_files(*paths):
    return all(path.is_file() for path in paths)

def prepare_phonon():
    revision = "510e1f77c7d596f36f70c0f4c793c66cc632c7fb"
    archive = download(
        f"https://codeload.github.com/eschmidbauer/phonon-2.5-c/tar.gz/{revision}",
        "109e90d4dbc9d0e995082404ba24dd57ceaa430375760d5856b8a5dc8f21a3ba",
    )
    attribution = distro_assets / "licenses" / "phonon25"
    attribution.mkdir(parents=True, exist_ok=True)
    (phonon / "csrc").mkdir(parents=True, exist_ok=True)
    with tarfile.open(fileobj=BytesIO(archive), mode="r:gz") as files:
        for member in files:
            path = Path(member.name)
            if not member.isfile() or path.parts[0] != f"phonon-2.5-c-{revision}":
                continue
            if len(path.parts) == 3 and path.parts[1] == "csrc" and path.suffix in {".c", ".h"}:
                (phonon / "csrc" / path.name).write_bytes(files.extractfile(member).read())
            if len(path.parts) == 2 and path.name in {"LICENSE", "NOTICE"}:
                (attribution / path.name).write_bytes(files.extractfile(member).read())

prepare_phonon()

def prepare_cactus():
    revision = "d5ad8824d2f5305114f9b2eceb1e7c682b4edfc1"
    base = f"https://huggingface.co/Cactus-Compute/cactus/resolve/{revision}/releases/4.2.2/android-arm64"
    cactus.mkdir(parents=True, exist_ok=True)
    for name, digest in (
        ("cactus.h", "79d1afac0ae2945590b55253de71a69c4e8ac79bd4e7d5d53bafd4ece36bab1b"),
        ("libcactus.a", "c46f6455475f7af2c03490ad4f2723f5fe928c90096e1b23aaec4b00493b59ea"),
    ):
        target = cactus / name
        if target.is_file() and sha256(target.read_bytes()).hexdigest() == digest:
            continue
        target.write_bytes(download(f"{base}/{name}", digest))

prepare_cactus()

def deb_payload(data):
    offset = 8
    while offset + 60 <= len(data):
        name = data[offset:offset + 16].strip().rstrip(b"/")
        length = int(data[offset + 48:offset + 58])
        start = offset + 60
        if name == b"data.tar.xz":
            return lzma.decompress(data[start:start + length])
        offset = start + length + length % 2
    raise ValueError("Debian archive lacks a data member")

if not all_files(
    ghostty / "arm64-v8a/libghostty-vt.a",
    ghostty / "include/ghostty/vt.h",
):
    archive = download(
        "https://github.com/arcboxlabs/expo-libghostty/releases/download/"
        "storage.libghostty-vt.b0947378349e.r3/libghostty-vt-android-b0947378349e-r3.tar.gz",
        "b38f032f3f5e42cd3686ba6a10ecbb0669382de8df74ddd44be30e362c637d96",
    )
    with tarfile.open(fileobj=BytesIO(archive), mode="r:gz") as files:
        for member in files:
            path = Path(member.name)
            if path.is_absolute() or ".." in path.parts or not member.isfile():
                continue
            if path.parts[0] == "include" or path == Path("arm64-v8a/libghostty-vt.a"):
                target = ghostty / path
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(files.extractfile(member).read())

packages = [
    ("proot", "p/proot/proot_5.1.107.104_aarch64.deb",
     "deecd14c8f2e05f2235d9edddc211ba288033091e10dbc06c0619a5af6f064db",
     {"bin/proot": "libproot.so", "libexec/proot/loader": "libproot-loader.so"}),
    ("libtalloc", "libt/libtalloc/libtalloc_2.5.0_aarch64.deb",
     "556591f43bb773ad8777e1a29522640866a55f95dab71914418b94a8c58ad5a7",
     {"lib/libtalloc.so.2.5.0": "libtalloc.so"}),
    ("libandroid-shmem", "liba/libandroid-shmem/libandroid-shmem_0.7_aarch64.deb",
     "0da3a24d558b93c92bcf8d611e0826a99ff96e396b148e6cdf33b47c47c57ff6",
     {"lib/libandroid-shmem.so": "libandroid-shmem.so"}),
]
for package, path, checksum, artifacts in packages:
    if all_files(
        *(libraries / name for name in artifacts.values()),
        notices / f"{package}.txt",
    ):
        continue
    data = download(f"https://packages.termux.dev/apt/termux-main/pool/main/{path}", checksum)
    with tarfile.open(fileobj=BytesIO(deb_payload(data))) as files:
        prefix = "./data/data/com.termux/files/usr/"
        for source, name in artifacts.items():
            payload = files.extractfile(prefix + source).read()
            if name in {"libproot.so", "libtalloc.so"}:
                # Android's APK native directory accepts filenames ending in .so.
                old = b"libtalloc.so.2\0"
                if payload.count(old) != 1:
                    raise ValueError(f"Unexpected talloc linker name in {name}")
                payload = payload.replace(old, b"libtalloc.so\0\0\0")
            (libraries / name).write_bytes(payload)
        license_member = files.getmember(prefix + f"share/doc/{package}/copyright")
        if license_member.isfile():
            (notices / f"{package}.txt").write_bytes(files.extractfile(license_member).read())
        else:
            (notices / f"{package}.txt").write_text(
                f"{package} license: {Path(license_member.linkname).name}\n"
                "Source recipes: https://github.com/termux/termux-packages\n"
            )

if not (distro_assets / "oxmgr-bin").is_file():
    oxmgr = download(
        "https://github.com/Vladimir-Urik/OxMgr/releases/download/v0.7.0/"
        "oxmgr-v0.7.0-aarch64-unknown-linux-musl.tar.gz",
        "e44dc90e224a97e52cbf8ae3376086798106b9f543f9befc0afaf5348aaa1c0d",
    )
    with tarfile.open(fileobj=BytesIO(oxmgr), mode="r:gz") as files:
        (distro_assets / "oxmgr-bin").write_bytes(files.extractfile("oxmgr").read())
