#!/usr/bin/env python3
"""Stage runtime/out/<abi> from an official APK, replacing only the JNI set.

The official APK already contains the exact runtime this source expects. This is
for test builds when the pinned package mirrors no longer serve the build inputs;
it is not a release-runtime builder.
"""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import shutil
import tempfile
import zipfile


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def assets_from_manifest(manifest: dict) -> list[str]:
    if manifest.get("schema") == 2:
        layers = manifest.get("layers")
        if not isinstance(layers, dict):
            raise ValueError("schema 2 manifest has no layers")
        return [layers[name]["asset"] for name in ("base", "engine")]
    rootfs = manifest.get("rootfs")
    if not isinstance(rootfs, str):
        raise ValueError("schema 1 manifest has no rootfs asset")
    return [rootfs]


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk")
    parser.add_argument("abi", choices=("arm64-v8a", "x86_64"))
    parser.add_argument("broker")
    parser.add_argument("--out", required=True)
    args = parser.parse_args()

    apk = Path(args.apk)
    broker = Path(args.broker)
    out = Path(args.out)
    if not apk.is_file() or not broker.is_file():
        raise SystemExit("stage runtime: missing APK or broker")

    assets_dir = out / "assets" / "runtime"
    jni_dir = out / "jniLibs" / args.abi
    shutil.rmtree(out, ignore_errors=True)
    assets_dir.mkdir(parents=True)
    jni_dir.mkdir(parents=True)

    with zipfile.ZipFile(apk) as archive, tempfile.TemporaryDirectory() as temporary:
        manifest_name = "assets/runtime/manifest.json"
        try:
            manifest = json.loads(archive.read(manifest_name))
        except KeyError as error:
            raise SystemExit("stage runtime: APK has no assets/runtime/manifest.json") from error
        if manifest.get("abi") != args.abi:
            raise SystemExit(f"stage runtime: APK ABI is {manifest.get('abi')!r}, expected {args.abi}")

        for asset in assets_from_manifest(manifest):
            source = f"assets/runtime/{asset}"
            try:
                data = archive.read(source)
            except KeyError as error:
                raise SystemExit(f"stage runtime: APK has no {source}") from error
            target = assets_dir / asset
            target.write_bytes(data)
            expected = None
            if manifest.get("schema") == 2:
                expected = manifest["layers"]["base" if "base-" in asset else "engine"]["sha256"]
            else:
                expected = manifest.get("rootfsSha256")
            if expected and sha256(target) != expected:
                raise SystemExit(f"stage runtime: checksum mismatch for {asset}")

        jni = manifest.get("jniLibs")
        if not isinstance(jni, dict):
            raise SystemExit("stage runtime: manifest has no jniLibs")
        for name, record in jni.items():
            source = f"lib/{args.abi}/{name}"
            try:
                data = archive.read(source)
            except KeyError as error:
                raise SystemExit(f"stage runtime: APK has no {source}") from error
            (jni_dir / name).write_bytes(data)
            if sha256(jni_dir / name) != record["sha256"] or (jni_dir / name).stat().st_size != record["bytes"]:
                raise SystemExit(f"stage runtime: JNI mismatch for {name}")

    broker_target = jni_dir / "libdroidspacesbroker.so"
    shutil.copy2(broker, broker_target)
    manifest["jniLibs"]["libdroidspacesbroker.so"] = {
        "sha256": sha256(broker_target),
        "bytes": broker_target.stat().st_size,
    }
    (assets_dir / "manifest.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n")
    print(f"staged {args.abi} runtime: {manifest['runtimeVersion']}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
