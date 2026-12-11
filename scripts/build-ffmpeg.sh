#!/usr/bin/env bash
# Cross-compiles FFmpeg shared libraries for Android with MediaCodec (hardware decode) support,
# plus dav1d, linked statically into libavcodec, for software AV1 decoding on phones without an
# AV1 hardware decoder.
# Output: third_party/ffmpeg/<abi>/{include,lib}, consumed by app/src/main/cpp/CMakeLists.txt.
# Requires curl, meson and ninja.
set -euo pipefail

FFMPEG_VERSION="${FFMPEG_VERSION:-7.1.5}"
DAV1D_VERSION="1.5.4"
DAV1D_SHA256="686616b7c69eb88d44459391ab25cac13b6647a3b288835c5784e71c1514a5c5"
API=24
ABIS="${ABIS:-arm64-v8a}"

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${ANDROID_HOME:-$HOME/Android/Sdk}"
NDK="${ANDROID_NDK_HOME:-$(ls -d "$SDK"/ndk/* | sort -V | tail -1)}"
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64"
WORK="$ROOT/build/ffmpeg"
SRC="$WORK/ffmpeg-$FFMPEG_VERSION"

mkdir -p "$WORK"
if [ ! -d "$SRC" ]; then
    curl -fL "https://ffmpeg.org/releases/ffmpeg-$FFMPEG_VERSION.tar.xz" -o "$WORK/ffmpeg.tar.xz"
    tar -xf "$WORK/ffmpeg.tar.xz" -C "$WORK"
fi
DAV1D_SRC="$ROOT/build/dav1d/dav1d-$DAV1D_VERSION"
if [ ! -d "$DAV1D_SRC" ]; then
    mkdir -p "$ROOT/build/dav1d"
    curl -fL "https://downloads.videolan.org/pub/videolan/dav1d/$DAV1D_VERSION/dav1d-$DAV1D_VERSION.tar.xz" \
        -o "$ROOT/build/dav1d/dav1d.tar.xz"
    echo "$DAV1D_SHA256  $ROOT/build/dav1d/dav1d.tar.xz" | sha256sum -c -
    tar -xf "$ROOT/build/dav1d/dav1d.tar.xz" -C "$ROOT/build/dav1d"
fi

for ABI in $ABIS; do
    case "$ABI" in
        arm64-v8a)   ARCH=aarch64; CPU=armv8-a; TRIPLE=aarch64-linux-android; MESON_CPU=aarch64 ;;
        armeabi-v7a) ARCH=arm;     CPU=armv7-a; TRIPLE=armv7a-linux-androideabi; MESON_CPU=arm ;;
        *) echo "Unsupported ABI $ABI" >&2; exit 1 ;;
    esac

    # dav1d: a static library with position-independent code, installed where only FFmpeg's
    # configure sees it (through pkg-config); it ends up inside libavcodec.so.
    DAV1D_BUILD="$ROOT/build/dav1d/build-$ABI"
    DAV1D_PREFIX="$ROOT/build/dav1d/install-$ABI"
    rm -rf "$DAV1D_BUILD" "$DAV1D_PREFIX"
    mkdir -p "$DAV1D_BUILD"
    cat > "$DAV1D_BUILD/cross.txt" <<CROSS
[binaries]
c = '$TOOLCHAIN/bin/$TRIPLE$API-clang'
ar = '$TOOLCHAIN/bin/llvm-ar'
strip = '$TOOLCHAIN/bin/llvm-strip'

[host_machine]
system = 'android'
cpu_family = '$MESON_CPU'
cpu = '$MESON_CPU'
endian = 'little'
CROSS
    meson setup "$DAV1D_BUILD" "$DAV1D_SRC" --cross-file "$DAV1D_BUILD/cross.txt" \
        --prefix="$DAV1D_PREFIX" --libdir=lib --buildtype=release --default-library=static \
        -Db_staticpic=true -Denable_tools=false -Denable_tests=false -Denable_examples=false
    ninja -C "$DAV1D_BUILD" install

    PREFIX="$ROOT/third_party/ffmpeg/$ABI"
    BUILD="$WORK/build-$ABI"
    rm -rf "$BUILD" "$PREFIX"
    mkdir -p "$BUILD"
    cd "$BUILD"

    # Only the cross-compiled dav1d is visible to pkg-config, never the build machine's libraries.
    PKG_CONFIG_LIBDIR="$DAV1D_PREFIX/lib/pkgconfig" "$SRC/configure" \
        --prefix="$PREFIX" \
        --target-os=android \
        --arch="$ARCH" \
        --cpu="$CPU" \
        --enable-cross-compile \
        --cc="$TOOLCHAIN/bin/$TRIPLE$API-clang" \
        --cxx="$TOOLCHAIN/bin/$TRIPLE$API-clang++" \
        --ar="$TOOLCHAIN/bin/llvm-ar" \
        --nm="$TOOLCHAIN/bin/llvm-nm" \
        --ranlib="$TOOLCHAIN/bin/llvm-ranlib" \
        --strip="$TOOLCHAIN/bin/llvm-strip" \
        --sysroot="$TOOLCHAIN/sysroot" \
        --enable-shared --disable-static --enable-pic \
        --disable-programs --disable-doc --disable-debug \
        --disable-avdevice --disable-avfilter --disable-postproc \
        --disable-encoders --disable-muxers --disable-devices \
        --disable-vulkan \
        --enable-network \
        --enable-jni --enable-mediacodec \
        --enable-libdav1d --pkg-config=pkg-config --pkg-config-flags=--static

    make -j"$(nproc)"
    make install
done

echo "FFmpeg $FFMPEG_VERSION installed to $ROOT/third_party/ffmpeg"
