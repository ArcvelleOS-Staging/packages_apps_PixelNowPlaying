#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Build PixelNowPlaying using the pinned Bianca UI and this tree's relay."""
import argparse
import copy
import hashlib
import os
from pathlib import Path
import ssl
import struct
import subprocess
import tempfile
import zipfile

DEFAULT_KEY = Path("vendor/arcvelle-priv/keys/nowplaying/arcvelle-nowplaying")
SOURCE = "3d160f9b5b4d0ced7262baa4863da8b3258fc163616b2d25fc98941512bda166"
CERT = "9b99da770883e902e0f4d0bc3f47bc4ab71d0799731d5b6ff084aea1cde567f3"


def chunks(buf):
    kind, pos, size = struct.unpack_from("<HHI", buf)
    if kind not in (2, 3) or size != len(buf):
        raise ValueError("Unexpected resource header")
    while pos < size:
        kind, header, length = struct.unpack_from("<HHI", buf, pos)
        if not 8 <= header <= length <= size - pos:
            raise ValueError("Unexpected chunk size")
        yield kind, pos, pos + header
        pos += length


def manifest(data, version):
    # Keep Bianca's package name, authorities, permission and component classes.
    buf = bytearray(data)
    replacements = {"2026.04.19.919868054.1-release": f"Arcvelle {version}"}
    names = []
    updated = False
    for kind, pos, start in chunks(buf):
        if kind == 1:
            count, styles, flags, offset = struct.unpack_from("<4I", buf, pos + 8)
            if flags & 0x100 or styles:
                raise ValueError("Expected unstyled UTF-16")
            struct.pack_into("<I", buf, pos + 16, flags & ~1)
            for i in range(count):
                at = pos + offset + struct.unpack_from("<I", buf, start + 4 * i)[0]
                size = struct.unpack_from("<H", buf, at)[0]
                end = at + 2 + size * 2
                name = buf[at+2:end].decode("utf-16le")
                names.append(name)
                if name in replacements:
                    value = replacements.pop(name)
                    if len(value) > size:
                        raise ValueError("String too long")
                    struct.pack_into("<H", buf, at, len(value))
                    buf[at+2:end] = value.encode("utf-16le").ljust(size * 2, b"\0")
        elif kind == 0x102:
            off, stride, count = struct.unpack_from("<3H", buf, start + 8)
            for i in range(count):
                at = start + off + i * stride
                if names[struct.unpack_from("<I", buf, at + 4)[0]] == "versionCode":
                    if struct.unpack_from("<I", buf, at + 16)[0] != 29437:
                        raise ValueError("Unknown version")
                    struct.pack_into("<I", buf, at + 16, version)
                    updated = True
    if replacements or not updated:
        raise ValueError(f"Unexpected manifest: {list(replacements)}")
    return buf


def run(*args):
    subprocess.run(args, check=True)


def build(args, work):
    root = Path(__file__).resolve().parents[1]
    tools = Path("out/host/linux-x86/bin")
    jdk = Path("prebuilts/jdk/jdk21/linux-x86").absolute()
    os.environ["JAVA_HOME"] = str(jdk)
    sdk = Path("prebuilts/sdk/current/public/android.jar")
    key = Path(str(args.key) + ".pk8")
    cert = Path(str(args.key) + ".x509.pem")
    if not key.is_file() or not cert.is_file():
        raise SystemExit(f"Missing signing pair for {args.key}. Both .pk8 and .x509.pem are required.")
    if hashlib.sha256(ssl.PEM_cert_to_DER_cert(cert.read_text())).hexdigest() != CERT:
        raise ValueError("Unexpected signing certificate")
    if hashlib.sha256(args.input.read_bytes()).hexdigest() != SOURCE:
        raise ValueError("Use the pinned upstream prebuilt")
    if not 29437 < args.version < 2**31 or args.output.exists():
        raise ValueError("Use a fresh output and increment the version")
    classes, dex = work / "classes", work / "dex"
    classes.mkdir()
    dex.mkdir()
    run(jdk / "bin/javac", "-proc:none", "--release", "17", "-cp", sdk,
        "-d", classes, *sorted((root / "src").rglob("*.java")))
    run(tools / "d8", "--release", "--min-api", "31", "--lib", sdk,
        "--output", dex, *sorted(classes.rglob("*.class")))
    if len(list(dex.glob("*.dex"))) != 1:
        raise ValueError("Relay did not fit one DEX")
    raw, aligned = work / "app.zip", work / "aligned.apk"
    signatures = {"META-INF/RELEASEK.SF", "META-INF/RELEASEK.RSA", "META-INF/MANIFEST.MF"}
    with zipfile.ZipFile(args.input) as src, zipfile.ZipFile(raw, "w") as dst:
        changes = {
            "AndroidManifest.xml": manifest(src.read("AndroidManifest.xml"), args.version),
            "classes4.dex": (dex / "classes.dex").read_bytes(),
        }
        for entry in src.infolist():
            if entry.filename in signatures:
                continue
            out = copy.copy(entry)
            out.extra = b""
            dst.writestr(out, changes.get(out.filename, src.read(entry)))
    run(tools / "zipalign", "-P", "16", "4", raw, aligned)
    signed = work / "signed.apk"
    run(tools / "apksigner", "sign", "--key", key, "--cert", cert,
        "--v4-signing-enabled", "false", "--out", signed, aligned)
    run(tools / "apksigner", "verify", "--verbose", "--print-certs", signed)
    run(tools / "zipalign", "-c", "-P", "16", "4", signed)
    with args.output.open("xb") as output:
        output.write(signed.read_bytes())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument(
        "--key", type=Path, default=DEFAULT_KEY,
        help="Signing key prefix without .pk8 or .x509.pem (default: %(default)s)",
    )
    parser.add_argument("--version", required=True, type=int)
    with tempfile.TemporaryDirectory() as tmp:
        build(parser.parse_args(), Path(tmp))
