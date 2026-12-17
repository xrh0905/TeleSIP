#!/usr/bin/env bash
# Cross-compile one video dependency for one Android ABI.
# Run inside the component's out-of-tree build directory under Git for Windows.
# Arguments: ndk make_dir arch component relative_src prefix root jobs
set -euo pipefail
export PATH=/usr/bin:$PATH
ndk=$(cygpath -u "$1")
make_dir=$(cygpath -u "$2")
arch=$3
component=$4
src=$5
prefix=$(cygpath -m "$6")
root=$(cygpath -m "$7")
jobs=$8
export ANDROID_NDK_ROOT="$ndk"
toolchain="$ndk/toolchains/llvm/prebuilt/windows-x86_64"
ndk_bin="$toolchain/bin"
sysroot=$(cygpath -m "$toolchain/sysroot")
export PATH="$make_dir/usr/bin:$ndk_bin:$PATH"
export LC_ALL=C
unset CC CXX AR RANLIB STRIP NM AS CROSS_COMPILE CFLAGS CXXFLAGS CPPFLAGS LDFLAGS PKG_CONFIG

case "$arch" in
  arm64-v8a)
    triple=aarch64-linux-android
    triple34=aarch64-linux-android34
    ffarch=aarch64
    vpx_target=arm64-android-gcc
    x264_host=aarch64-linux-android
    ;;
  x86_64)
    triple=x86_64-linux-android
    triple34=x86_64-linux-android34
    ffarch=x86_64
    vpx_target=x86_64-android-gcc
    x264_host=x86_64-linux-android
    ;;
  *) echo "Unsupported ABI: $arch" >&2; exit 2 ;;
esac

cc="$triple34-clang"
cxx="$triple34-clang++"
ar=llvm-ar
ranlib=llvm-ranlib
nm=llvm-nm
strip=llvm-strip
strings=llvm-strings
cflags="-fPIC -O2 -ffile-prefix-map=$root=."

echo "==> building $component for $arch with $cc (-j$jobs)"
case "$component" in
  libx264)
    x264_asm=()
    if [ "$arch" = x86_64 ]; then x264_asm=(--disable-asm); fi
    CC="$cc" AR="$ar" RANLIB="$ranlib" STRIP="$strip" STRINGS="$strings" \
      PKGCONFIG=false bash "$src/configure" \
        --prefix="$prefix" --host="$x264_host" --sysroot="$sysroot" \
        --enable-static --disable-cli --disable-opencl --enable-pic \
        --bit-depth=8 --chroma-format=420 \
        "${x264_asm[@]}" \
        --disable-avs --disable-swscale --disable-lavf --disable-ffms \
        --disable-gpac --disable-lsmash --disable-bashcompletion \
        --extra-cflags="$cflags" --extra-ldflags="-lm"
    make -j"$jobs"
    make install
    ;;
  libvpx)
    vpx_flags=(
      --target="$vpx_target" --prefix="$prefix"
      --disable-shared --enable-static
      --disable-examples --disable-tools --disable-docs --disable-unit-tests
      --disable-decode-perf-tests --disable-encode-perf-tests
      --disable-webm-io --disable-libyuv --disable-vp9 --enable-vp8
      --disable-postproc
      --extra-cflags="$cflags"
    )
    if [ "$arch" = x86_64 ]; then
      # libvpx has no --disable-asm; disabling MMX turns off all x86 SIMD
      # asm, so no nasm/yasm is required.
      vpx_flags+=(--disable-mmx --disable-runtime-cpu-detect)
    fi
    CC="$cc" CXX="$cxx" LD="$cc" AR="$ar" RANLIB="$ranlib" STRIP="$strip" AS="$cc" \
      bash "$src/configure" "${vpx_flags[@]}"
    make -j"$jobs"
    make install
    ;;
  ffmpeg)
    # Git for Windows has no pkg-config; FFmpeg only needs x264 here.
    cat > pkg-config <<EOF
#!/bin/sh
prefix='$prefix'
case "\$1" in
  --version) echo 1.0 ;;
  --exists) exit 0 ;;
  --cflags) echo "-I\$prefix/include" ;;
  --libs) echo "-L\$prefix/lib -lx264 -lm" ;;
  --variable=includedir) echo "\$prefix/include" ;;
  *) exit 0 ;;
esac
EOF
    chmod +x pkg-config
    ffmpeg_asm=()
    if [ "$arch" = x86_64 ]; then ffmpeg_asm=(--disable-x86asm); fi
    "$src/configure" \
      --prefix="$prefix" \
      --enable-cross-compile --target-os=android --arch="$ffarch" \
      --cc="$cc" --cxx="$cxx" --host-cc="$cc" --ar="$ar" --ranlib="$ranlib" \
      --nm="$nm" --strip="$strip" --sysroot="$sysroot" \
      --pkg-config="$PWD/pkg-config" \
      --enable-static --disable-shared --enable-pic \
      --enable-gpl --enable-libx264 \
      --disable-everything --disable-programs --disable-doc --disable-autodetect \
      --disable-network --disable-avdevice --disable-avfilter --disable-avformat \
      --disable-swscale --disable-swresample --disable-postproc \
      "${ffmpeg_asm[@]}" \
      --enable-decoder=h264 --enable-encoder=libx264 \
      --enable-parser=h264,hevc \
      --extra-cflags="-I$prefix/include $cflags" \
      --extra-ldflags="-L$prefix/lib"
    make -j"$jobs"
    make install
    ;;
  *) echo "Unsupported component: $component" >&2; exit 2 ;;
esac
