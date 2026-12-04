#!/usr/bin/env python3
"""Check ARM64 instrumentation, private runtimes and profile-use linking (synthetic fixture)."""
from __future__ import annotations
import argparse
import hashlib
import os
from pathlib import Path
import re
import subprocess


def main() -> None:
    root = Path(__file__).resolve().parents[1]
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sdk-root", type=Path, default=Path(os.environ.get("ANDROID_SDK_ROOT", Path(os.environ["LOCALAPPDATA"]) / "Android/Sdk")))
    args = parser.parse_args()
    fixture = root / "out/pgo-toolchain-checks"
    fixture.mkdir(parents=True, exist_ok=True)
    cmake = root / "tools/cmake-3.30.8-windows-x86_64/bin/cmake.exe"
    ndk = args.sdk_root / "ndk/29.0.14206865"
    llvm = ndk / "toolchains/llvm/prebuilt/windows-x86_64/bin"
    (fixture / "CMakeLists.txt").write_text('cmake_minimum_required(VERSION 3.28)\nproject(pgo_fixture LANGUAGES CXX)\ninclude("' + (root / 'android/cmake/ObsPgo.cmake').as_posix() + '")\nadd_library(pgo-fixture SHARED fixture.cpp)\ntarget_compile_options(pgo-fixture PRIVATE -flto=thin)\ntarget_link_options(pgo-fixture PRIVATE -flto=thin)\n', encoding="utf-8")
    source = fixture / "fixture.cpp"
    source.write_text('extern "C" __attribute__((visibility("default"))) int smoke(int x) { return x > 10 ? x * 2 : x + 1; }\n', encoding="utf-8")

    def configure(mode: str, profile: Path | None = None, expect_success: bool = True) -> Path:
        build = fixture / (mode.lower() if expect_success else "rejected")
        command = [str(cmake), "-S", str(fixture), "-B", str(build), "-G", "Ninja", "-DCMAKE_MAKE_PROGRAM=" + str(args.sdk_root / "cmake/3.22.1/bin/ninja.exe"), "-DCMAKE_TOOLCHAIN_FILE=" + str(ndk / "build/cmake/android.toolchain.cmake"), "-DANDROID_ABI=arm64-v8a", "-DANDROID_PLATFORM=android-29", "-DOBS_ANDROID_PGO_MODE=" + mode, "-DOBS_ANDROID_PGO_PROFILE=" + str(profile or "")]
        with (fixture / (build.name + "-configure.log")).open("wb") as log:
            result = subprocess.run(command, stdout=log, stderr=subprocess.STDOUT)
        assert (result.returncode == 0) == expect_success, "Unexpected configure result: " + str(build)
        return build

    generate = configure("GENERATE")
    subprocess.run([str(cmake), "--build", str(generate)], check=True)
    exports = subprocess.check_output([str(llvm / "llvm-nm.exe"), "--dynamic", "--defined-only", str(generate / "libpgo-fixture.so")], text=True)
    assert "obs_android_pgo_dump_module" in exports
    assert "__llvm_profile_dump" not in exports, "Profiling runtimes must be local to each DSO"
    ir = fixture / "fixture.ll"
    subprocess.run([str(llvm / "clang++.exe"), "--target=aarch64-linux-android29", "-S", "-emit-llvm", "-fprofile-instr-generate", str(source), "-o", str(ir)], check=True)
    text = ir.read_text()
    definition = next(line for line in text.splitlines() if line.startswith("@__profd_smoke ="))
    function_hash = re.findall(r"i64 (-?\d+)", definition)[1]
    counters = int(re.search(r"@__profc_smoke = .*?\[(\d+) x i64\]", text)[1])
    raw_text = fixture / "fixture.proftext"
    raw_text.write_text("smoke\n# Func Hash:\n" + function_hash + "\n# Num Counters:\n" + str(counters) + "\n# Counter Values:\n" + "\n".join(["100"] * counters) + "\n", encoding="utf-8")
    profile = fixture / "fixture.profdata"
    subprocess.run([str(llvm / "llvm-profdata.exe"), "merge", "-sparse", str(raw_text), "-o", str(profile)], check=True)
    use = configure("USE", profile)
    subprocess.run([str(cmake), "--build", str(use)], check=True)
    exports = subprocess.check_output([str(llvm / "llvm-nm.exe"), "--dynamic", "--defined-only", str(use / "libpgo-fixture.so")], text=True)
    assert "obs_android_pgo_dump_module" not in exports
    previous = hashlib.sha256(profile.read_bytes()).hexdigest()
    raw_text.write_text(raw_text.read_text().replace("\n100\n", "\n200\n"), encoding="utf-8")
    subprocess.run([str(llvm / "llvm-profdata.exe"), "merge", "-sparse", str(raw_text), "-o", str(profile)], check=True)
    current = hashlib.sha256(profile.read_bytes()).hexdigest()
    assert previous != current
    subprocess.run([str(cmake), "--build", str(use)], check=True)
    assert current in (use / "build.ninja").read_text(), "Replacing a profile must invalidate compiled objects"
    configure("USE", fixture / "missing.profdata", expect_success=False)
    print("PGO_TOOLCHAIN_PASS: ARM64/ThinLTO, private DSO runtimes, profile-use linking, profile invalidation and rejection")
    print("Synthetic compiler fixture only; this does not train or benchmark OBS.")


if __name__ == "__main__":
    main()
