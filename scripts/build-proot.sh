#!/usr/bin/env bash
# Builds PRoot and its loader for Android arm64 from pinned sources, for the on-device server
# ("Run on This Phone", debug builds only). The outputs are ELF executables named lib*.so so the
# installer extracts them to the app's read-only nativeLibraryDir, the one place an app targeting
# API 29+ may exec from.
#   ANDROID_NDK_HOME=~/Library/Android/sdk/ndk/<version> scripts/build-proot.sh
# Writes feature/system/src/debug/jniLibs/arm64-v8a/{libproot.so,libproot_loader.so} and the
# licence texts under feature/system/src/debug/assets/licenses/.
set -euo pipefail
cd "$(dirname "$0")/.."
repo=$(pwd)

PROOT_REPO=https://github.com/termux/proot
PROOT_COMMIT=c0b2d098469a64a88c0a7e240b1a1dc252988cdb
TALLOC_VERSION=2.4.3
TALLOC_SHA256=dc46c40b9f46bb34dd97fe41f548b0e8b247b77a918576733c528e83abd854dd
API=33

ndk=${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME to an Android NDK (r28 or newer)}
host=$(uname -s | tr '[:upper:]' '[:lower:]')-x86_64
tc="$ndk/toolchains/llvm/prebuilt/$host/bin"
[[ -x "$tc/clang" ]] || { echo "No NDK toolchain at $tc" >&2; exit 1; }
cc="$tc/aarch64-linux-android$API-clang"

work=${PROOT_BUILD_DIR:-"$repo/build/proot-native"}
rm -rf "$work"
mkdir -p "$work/talloc-out"
cd "$work"

echo "== talloc $TALLOC_VERSION"
curl -fsSLo talloc.tar.gz "https://www.samba.org/ftp/talloc/talloc-$TALLOC_VERSION.tar.gz"
echo "$TALLOC_SHA256  talloc.tar.gz" | shasum -a 256 -c -
tar xzf talloc.tar.gz
# talloc.c alone, against a hand-written config.h for bionic: waf can't cross-compile without a
# cross-answers file, and PRoot needs nothing else from the package.
cat > talloc-out/config.h <<'EOF'
#define HAVE_STDINT_H 1
#define HAVE_INTTYPES_H 1
#define HAVE_STDBOOL_H 1
#define HAVE_STRING_H 1
#define HAVE_STRINGS_H 1
#define HAVE_UNISTD_H 1
#define HAVE_SYS_TYPES_H 1
#define HAVE_MALLOC_H 1
#define HAVE_DLFCN_H 1
#define HAVE_BOOL 1
#define HAVE__Bool 1
#define HAVE_INTPTR_T 1
#define HAVE_UINTPTR_T 1
#define HAVE_PTRDIFF_T 1
#define HAVE_VA_COPY 1
#define HAVE_C99_VSNPRINTF 1
#define HAVE_VSNPRINTF 1
#define HAVE_SNPRINTF 1
#define HAVE_STRNLEN 1
#define HAVE_STRNDUP 1
#define HAVE_STRDUP 1
#define HAVE_MEMMOVE 1
#define HAVE_SETENV 1
#define HAVE_UNSETENV 1
#define HAVE_SETLINEBUF 1
#define HAVE_USLEEP 1
#define HAVE_DLSYM 1
#define HAVE_DLOPEN 1
#define HAVE_CONSTRUCTOR_ATTRIBUTE 1
#define HAVE_DESTRUCTOR_ATTRIBUTE 1
#define HAVE_SYS_AUXV_H 1
#define HAVE_GETAUXVAL 1
#define HAVE_FUNCTION_MACRO 1
#define HAVE___ATTRIBUTE__ 1
#define HAVE_VISIBILITY_ATTR 1
#define TALLOC_BUILD_VERSION_MAJOR 2
#define TALLOC_BUILD_VERSION_MINOR 4
#define TALLOC_BUILD_VERSION_RELEASE 3
EOF
"$cc" -O2 -fPIC -D_GNU_SOURCE -D__STDC_WANT_LIB_EXT1__=1 -DHAVE_CONFIG_H \
  -Italloc-out -I"talloc-$TALLOC_VERSION" -I"talloc-$TALLOC_VERSION/lib/replace" \
  -c "talloc-$TALLOC_VERSION/talloc.c" -o talloc-out/talloc.o
"$tc/llvm-ar" rcs talloc-out/libtalloc.a talloc-out/talloc.o
cp "talloc-$TALLOC_VERSION/talloc.h" talloc-out/

echo "== proot $PROOT_COMMIT"
git init -q proot
git -C proot fetch -q --depth 1 "$PROOT_REPO" "$PROOT_COMMIT"
git -C proot checkout -q FETCH_HEAD
make_args=(
  -C proot/src
  CC="$cc"
  STRIP="$tc/llvm-strip"
  OBJCOPY="$tc/llvm-objcopy"
  OBJDUMP="$tc/llvm-objdump"
  # A CFLAGS on the command line replaces the makefile's own, which carried this define. The
  # loader lives next to proot in nativeLibraryDir; the app passes its path in PROOT_LOADER.
  CFLAGS="-O2 -Wno-error=implicit-function-declaration -DPROOT_UNBUNDLE_LOADER='\"/nonexistent\"'"
  CPPFLAGS="-D_FILE_OFFSET_BITS=64 -D_GNU_SOURCE -I. -I$work/proot/src -I$work/talloc-out"
  LDFLAGS="-L$work/talloc-out -ltalloc -Wl,-z,noexecstack -Wl,-z,max-page-size=16384"
  PROOT_UNBUNDLE_LOADER=/nonexistent
  # 64-bit only: no armeabi-v7a guests.
  HAS_LOADER_32BIT=
)
make "${make_args[@]}" -j4 loader/loader
# The makefile derives this with gawk; generate it portably instead.
"$tc/llvm-readelf" -s proot/src/loader/loader | python3 -c '
import sys
symbols = {}
for line in sys.stdin:
    parts = line.split()
    if len(parts) >= 8:
        try:
            symbols[parts[7]] = int(parts[1], 16)
        except ValueError:
            pass
print("#include <unistd.h>")
print("const ssize_t offset_to_pokedata_workaround=%d;" % (symbols["pokedata_workaround"] - symbols["_start"]))
' > proot/src/loader/loader-info.c
make "${make_args[@]}" -j4 proot

out="$repo/feature/system/src/debug/jniLibs/arm64-v8a"
mkdir -p "$out"
"$tc/llvm-strip" -o "$out/libproot.so" proot/src/proot
"$tc/llvm-strip" -o "$out/libproot_loader.so" proot/src/loader/loader
licenses="$repo/feature/system/src/debug/assets/licenses"
mkdir -p "$licenses"
cp proot/COPYING "$licenses/PRoot-GPL-2.0.txt"
cp "talloc-$TALLOC_VERSION/LICENSE" "$licenses/talloc-LGPL-3.0.txt"
echo "== done"
ls -l "$out"
