#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-2.0-or-later
set -euo pipefail
root_raw=$(cd "$(dirname "$0")/.." && pwd)
if [[ "$root_raw" == *" "* ]]; then
  root=$(cygpath -u "$(cygpath -d "$root_raw")")
else
  root="$root_raw"
fi
: "${ANDROID_NDK_ROOT:?Set ANDROID_NDK_ROOT to Android NDK 29.0.14206865}"
if command -v cygpath >/dev/null 2>&1; then
  ndk=$(cygpath -u "$ANDROID_NDK_ROOT")
  host_tag="windows-x86_64"
  exe=".exe"
else
  ndk="$ANDROID_NDK_ROOT"
  host_tag="linux-x86_64"
  exe=""
fi
llvm="$ndk/toolchains/llvm/prebuilt/$host_tag/bin"
jobs=$(nproc 2>/dev/null || echo 6)
src="$root/upstream/deps/ffmpeg"
build="$root/out/build/ffmpeg-arm64"
prefix="$root/out/deps/arm64-v8a"
mkdir -p "$build" "$prefix"
cd "$build"
export PATH="$llvm:$PATH"
# Git Bash plus NDK make avoids introducing a Linux/glibc toolchain.
cc="$(cygpath -m "$llvm/clang.exe") --target=aarch64-linux-android29"
if [[ ! -f ffbuild/config.mak || ! -f ffbuild/android-config-v4-shared ]]; then
  rm -rf "$build"/* "$build"/.[!.]* 2>/dev/null || true
  rm -f "$prefix/lib"/libav*.a "$prefix/lib"/libsw*.a "$prefix/lib"/libav*.so* "$prefix/lib"/libsw*.so*
  bash "$src/configure" \
    --prefix="$(cygpath -m "$prefix")" \
    --target-os=android --arch=aarch64 --enable-cross-compile \
    --cc="$cc" --cxx="$(cygpath -m "$llvm/clang++.exe") --target=aarch64-linux-android29" \
    --host-cc="$cc" \
    --ar="$(cygpath -m "$llvm/llvm-ar.exe")" \
    --nm="$(cygpath -m "$llvm/llvm-nm.exe")" \
    --ranlib="$(cygpath -m "$llvm/llvm-ranlib.exe")" \
    --strip="$(cygpath -m "$llvm/llvm-strip.exe")" \
    --disable-static --enable-shared --enable-pic --disable-symver \
    --disable-programs --disable-doc --disable-debug --disable-autodetect \
    --disable-avdevice --disable-avfilter --disable-gpl --disable-nonfree --enable-zlib --enable-mbedtls --enable-version3 \
    --extra-cflags="-O2 -fPIC -I$(cygpath -m "$prefix/include")" \
    --extra-ldflags="-L$(cygpath -m "$prefix/lib") -Wl,-z,max-page-size=16384 -Wl,--exclude-libs,ALL" \
    --extra-libs='-lmbedtls -lmbedx509 -lmbedcrypto -leverest -lp256m'
  # Keep SLIBNAME_WITH_MAJOR distinct during build to avoid a circular make rule,
  # but stamp unversioned SONAME (libavcodec.so, etc.) and install unversioned .so for Android.
  sed -i 's|-Wl,-soname,\$(SLIBNAME_WITH_MAJOR)|-Wl,-soname,$(SLIBNAME)|g' ffbuild/config.mak
  sed -i 's|^SLIB_INSTALL_NAME=.*|SLIB_INSTALL_NAME=$(SLIBNAME)|' ffbuild/config.mak
  sed -i 's|^SLIB_INSTALL_LINKS=.*|SLIB_INSTALL_LINKS=|' ffbuild/config.mak
  sed -i 's|^RESPONSE_FILES=.*|RESPONSE_FILES=yes|' ffbuild/config.mak
  printf 'PNG, zlib, mbedTLS and shared Android .so enabled\n' > ffbuild/android-config-v4-shared
fi
# The NDK ships native Windows make; translate configure's MSYS source path in
# generated makefiles only. Keep the pinned FFmpeg source tree untouched.
native_src=$(cygpath -m "$src")
sed -i "s|$src|$native_src|g" Makefile ffbuild/config.mak
# Native Windows shells cap an echo command before a large archive/link object list.
# GNU make's file function writes the response file without a shell or truncation.
cp "$src/Makefile" ffbuild/android-Makefile
cp "$src/ffbuild/library.mak" ffbuild/android-library.mak
sed -i 's|include $(SRC_PATH)/ffbuild/library.mak|include ffbuild/android-library.mak|' ffbuild/android-Makefile
sed -i 's|$(Q)echo $\^ > $@.objs|$(file >$@.objs,$^)|' ffbuild/android-library.mak
sed -i 's|$(Q)echo \$\$(filter %.o,\$\$\^) > \$\$@.objs|$$(file >$$@.objs,$$(filter %.o,$$^))|' ffbuild/android-library.mak
sed -i 's|\$\$(INSTALL) -m 644 \$\$\^ "$(INCINSTDIR)"|$$(file >ffbuild/lib$(NAME).hdrs,$$^)\n\ttr -d "\\r" < ffbuild/lib$(NAME).hdrs \| xargs -r -n 16 $$(INSTALL) -m 644 -t "$(INCINSTDIR)"|' ffbuild/android-library.mak
printf 'include ffbuild/android-Makefile\n' > Makefile
make_bin="$ndk/prebuilt/windows-x86_64/bin/make.exe"
make_shell=$(cygpath -m "$(cygpath -d /usr/bin/sh.exe)")
if [[ "$make_shell" == *" "* && -x /c/msys64/usr/bin/sh.exe ]]; then
  make_shell="C:/msys64/usr/bin/sh.exe"
fi
"$make_bin" -j"$jobs" "SHELL=$make_shell"
"$make_bin" install V=1 "SHELL=$make_shell"
rm -f "$prefix/lib"/libav*.so.* "$prefix/lib"/libsw*.so.*
