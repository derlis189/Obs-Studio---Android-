#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-2.0-or-later
set -euo pipefail
root_raw=$(cd "$(dirname "$0")/.." && pwd)
if [[ "$root_raw" == *" "* ]]; then
  root=$(cygpath -u "$(cygpath -d "$root_raw")")
else
  root="$root_raw"
fi
ndk=${ANDROID_NDK_ROOT:-/c/Users/derli/AppData/Local/Android/Sdk/ndk/29.0.14206865}
ndk=$(cygpath -u "$ndk")
llvm="$ndk/toolchains/llvm/prebuilt/windows-x86_64/bin"
src="$root/upstream/deps/x264"
build="$root/out/build/x264-arm64"
prefix="$root/out/deps/arm64-v8a"

x264_commit="0480cb05fa188d37ae87e8f4fd8f1aea3711f7ee"
if [[ ! -d "$src/.git" ]]; then
  mkdir -p "$(dirname "$src")"
  git clone --no-checkout https://code.videolan.org/videolan/x264.git "$src"
  git -C "$src" checkout "$x264_commit"
fi
actual_commit=$(git -C "$src" rev-parse HEAD)
if [[ "$actual_commit" != "$x264_commit" ]]; then
  echo "Unexpected x264 commit: $actual_commit (expected $x264_commit)" >&2
  exit 1
fi

mkdir -p "$build" "$prefix" "$build/shim"
cat > "$build/shim/strings" <<EOF
#!/usr/bin/env bash
exec "$(cygpath -m "$llvm/llvm-strings.exe")" "\$@"
EOF
chmod +x "$build/shim/strings"
cd "$build"
export PATH="$build/shim:$llvm:$PATH"
export STRINGS="$build/shim/strings"
export CC="$(cygpath -m "$llvm/clang.exe") --target=aarch64-linux-android29"
export AS="$CC"
export AR="$(cygpath -m "$llvm/llvm-ar.exe")"
export RANLIB="$(cygpath -m "$llvm/llvm-ranlib.exe")"
export STRIP="$(cygpath -m "$llvm/llvm-strip.exe")"

if [[ ! -f config.mak ]]; then
  bash "$src/configure" \
    --prefix="$(cygpath -m "$prefix")" \
    --host=aarch64-linux-android \
    --enable-static \
    --enable-pic \
    --disable-cli \
    --disable-opencl \
    --disable-lavf \
    --disable-ffms \
    --disable-gpac \
    --disable-lsmash \
    --extra-cflags="-O3 -fPIC" \
    --extra-ldflags="-Wl,-z,max-page-size=16384"
fi

make_bin="$ndk/prebuilt/windows-x86_64/bin/make.exe"
make_shell=$(cygpath -m "$(cygpath -d /usr/bin/sh.exe)")
if [[ "$make_shell" == *" "* && -x /c/msys64/usr/bin/sh.exe ]]; then
  make_shell="C:/msys64/usr/bin/sh.exe"
fi
"$make_bin" -j6 "SHELL=$make_shell" lib-static
"$make_bin" "SHELL=$make_shell" install-lib-static
