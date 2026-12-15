#!/usr/bin/env bash
# Run inside the ABI's out-of-tree build directory under Git for Windows.
set -euo pipefail
export PATH=/usr/bin:$PATH
ANDROID_NDK_ROOT=$(cygpath -u "$1")
make_dir=$(cygpath -u "$2")
perl_dir=$(cygpath -u "$3")
export ANDROID_NDK_ROOT
export PATH="$make_dir/usr/bin:$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/windows-x86_64/bin:$PATH"
# Git's Perl omits several core modules that OpenSSL's Configure imports.
export PERL5LIB="$perl_dir/usr/share/perl5/core_perl"
export LC_ALL=C
unset CC CXX AR RANLIB CROSS_COMPILE CFLAGS CXXFLAGS CPPFLAGS LDFLAGS
case "$4" in
  arm64-v8a) target=android-arm64 ;;
  x86_64)    target=android-x86_64 ;;
  *) exit 2 ;;
esac
perl "$5/Configure" "$target" -D__ANDROID_API__=34 -Wno-macro-redefined \
  no-shared no-tests no-docs no-apps no-module no-engine no-dso no-legacy no-fips \
  -fPIC -fvisibility=hidden --prefix=/telesip --libdir=lib
make -s -j"$6" build_libs
