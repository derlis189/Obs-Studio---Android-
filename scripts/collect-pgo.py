#!/usr/bin/env python3
"""Dump one Android training process, extract private LLVM profiles and merge them."""
from __future__ import annotations
import argparse
import hashlib
import json
import os
import pathlib
import re
import subprocess
import tarfile


def main() -> None:
    root = pathlib.Path(__file__).resolve().parents[1]
    sdk = pathlib.Path(os.environ.get("ANDROID_SDK_ROOT", pathlib.Path(os.environ["LOCALAPPDATA"]) / "Android/Sdk"))
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--package", default="org.obsandroid.port.egmtest")
    parser.add_argument("--out", type=pathlib.Path, default=root / "out/pgo/collected")
    parser.add_argument("--adb", type=pathlib.Path, default=sdk / "platform-tools/adb.exe")
    parser.add_argument("--llvm-profdata", type=pathlib.Path, default=sdk / "ndk/29.0.14206865/toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-profdata.exe")
    args = parser.parse_args()
    if not re.fullmatch(r"[a-zA-Z0-9_.]+", args.package):
        parser.error("Invalid package")
    adb = [str(args.adb), "-s", args.serial]
    # This broadcast waits for the debug receiver's async dump to complete.
    response = subprocess.check_output(adb + ["shell", "am", "broadcast", "-a", "org.obsandroid.port.DUMP_PGO", "-n", args.package + "/org.obsandroid.port.PgoProfileReceiver"], text=True)
    result = re.search(r"Broadcast completed: result=(\d+)", response)
    if not result or int(result[1]) == 0:
        raise SystemExit("No new profiles dumped. Use a GENERATE APK and dump once per running process.")
    args.out.mkdir(parents=True, exist_ok=True)
    archive = args.out / "profiles.tar"
    with archive.open("wb") as output:
        subprocess.run(adb + ["exec-out", "run-as", args.package, "tar", "-C", "files/pgo", "-cf", "-", "."], stdout=output, check=True)
    raw = args.out / "raw"
    raw.mkdir(exist_ok=True)
    profiles: list[pathlib.Path] = []
    total = 0
    with tarfile.open(archive) as source:
        for member in source:
            name = pathlib.PurePosixPath(member.name).name
            if not member.isfile() or not re.fullmatch(r"obs-[A-Za-z0-9_-]+\.profraw", name):
                continue
            total += member.size
            if member.size > 64 * 1024 * 1024 or total > 512 * 1024 * 1024 or len(profiles) >= 512:
                raise SystemExit("Profile archive exceeds training limits")
            data = source.extractfile(member)
            if data is None:
                continue
            path = raw / name
            path.write_bytes(data.read())
            profiles.append(path)
    if not profiles:
        raise SystemExit("No .profraw files in the application's private profiling directory")
    merged = args.out / "obs.profdata"
    subprocess.run([str(args.llvm_profdata), "merge", "-sparse", *map(str, profiles), "-o", str(merged)], check=True)
    version = subprocess.check_output([str(args.llvm_profdata), "--version"], text=True)
    (args.out / "provenance.json").write_text(json.dumps({"package": args.package, "modules_dumped": int(result[1]), "profiles": len(profiles), "profile_bytes": total, "llvm": version.strip(), "merged_sha256": hashlib.sha256(merged.read_bytes()).hexdigest()}, indent=2) + "\n", encoding="utf-8")
    print(f"Merged {len(profiles)} profiles: {merged}")


if __name__ == "__main__":
    main()
