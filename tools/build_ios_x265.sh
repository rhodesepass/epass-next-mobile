#!/bin/sh
# Xcode: "$SRCROOT/../tools/build_ios_x265.sh" "$BUILT_PRODUCTS_DIR/x265"
# Standalone: PLATFORM_NAME=iphonesimulator ARCHS=arm64 tools/build_ios_x265.sh
set -eu

platform=${PLATFORM_NAME:-iphoneos}
archs=${ARCHS:-arm64}
min=${IPHONEOS_DEPLOYMENT_TARGET:-16.0}
case $platform in
    iphoneos) suffix='' ;;
    iphonesimulator) suffix=-simulator ;;
    *) echo "Unsupported iOS platform: $platform" >&2; exit 1 ;;
esac

# Keep the source and digest in one place with the Android build.
android="$(dirname "$0")/../cast/src/main/cpp/CMakeLists.txt"
url=$(sed -n 's/^FetchContent_Declare(x265 URL \([^ ]*\)$/\1/p' "$android")
sha=$(sed -n 's/^[[:space:]]*URL_HASH SHA256=\([0-9a-f]*\)$/\1/p' "$android")
if [ -z "$url" ] || [ "${#sha}" -ne 64 ]; then
    echo "Could not find the pinned x265 source in $android" >&2
    exit 1
fi

cache=${EPASS_X265_CACHE:-"$HOME/Library/Caches/epass-setup/x265"}
out=${1:-"$cache/$platform-$(echo "$archs" | tr ' ' '-')"}
sdk=$(xcrun --sdk "$platform" --show-sdk-path)
mkdir -p "$cache" "$out/include" "$out/lib"
# The extension and the app may start simultaneously. shlock recovers stale PIDs.
while ! /usr/bin/shlock -p "$$" -f "$cache/.build-lock"; do sleep 1; done
trap 'unlink "$cache/.build-lock"' EXIT

# The universal2 wheels supply native tools in a private build cache. This
# avoids requiring Homebrew or changing the system Python installation.
host="$cache/host-3.31.6-1.11.1.3"
cmake="$host/cmake/data/bin/cmake"
ninja="$host/bin/ninja"
if [ ! -x "$cmake" ] || [ ! -x "$ninja" ]; then
    cat > "$cache/requirements.txt" <<'EOF'
cmake==3.31.6 --hash=sha256:da9d4fd9abd571fd016ddb27da0428b10277010b23bb21e3678f8b9e96e1686e
ninja==1.11.1.3 --hash=sha256:2b4879ea3f1169f3d855182c57dcc84d1b5048628c8b7be0d702b81882a37237
EOF
    /usr/bin/python3 -m pip --disable-pip-version-check install --only-binary=:all: \
        --require-hashes --no-deps --target "$host" --upgrade -r "$cache/requirements.txt"
fi

source="$cache/source-$sha"
if [ ! -f "$source/source/x265.h" ]; then
    archive="$cache/${url##*/}"
    if [ ! -s "$archive" ] || [ "$(shasum -a 256 "$archive" | cut -d ' ' -f1)" != "$sha" ]; then
        curl --fail --silent --show-error --location --retry 2 --proto '=https' \
            --connect-timeout 15 --max-time 120 -o "$archive.part" "$url"
        echo "$sha  $archive.part" | shasum -a 256 -c -
        mv "$archive.part" "$archive"
    fi
    unpack=$(mktemp -d "$cache/unpack.XXXXXX")
    tar -xzf "$archive" -C "$unpack" --strip-components 1
    mv "$unpack" "$source"
fi

# x265 invokes clang++ directly for ARM assembly. Both the target triple and
# the sysroot are needed, otherwise the object files target the build host.
unset CC CXX CFLAGS CXXFLAGS CPPFLAGS LDFLAGS
key=$( (cat "$0"; echo "$sdk $min $sha") | shasum -a 256 | cut -c1-16)
set --
for arch in $archs; do
    case "$platform-$arch" in
        *-arm64) asm=ON ;;
        iphonesimulator-x86_64) asm=OFF ;;
        *) echo "Unsupported x265 target: $platform-$arch" >&2; exit 1 ;;
    esac
    build="$cache/build-$platform-$arch-$key"
    if [ ! -s "$build/libx265.a" ]; then
        echo "Building x265 for $platform $arch"
        target="$arch-apple-ios$min$suffix"
        "$cmake" -S "$source/source" -B "$build" -G Ninja -DCMAKE_MAKE_PROGRAM="$ninja" \
            -DCMAKE_SYSTEM_NAME=iOS -DCMAKE_OSX_SYSROOT="$sdk" -DCMAKE_OSX_ARCHITECTURES="$arch" \
            -DCMAKE_OSX_DEPLOYMENT_TARGET="$min" -DCMAKE_BUILD_TYPE=Release \
            -DCMAKE_TRY_COMPILE_TARGET_TYPE=STATIC_LIBRARY -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
            -DCMAKE_C_FLAGS=-fapplication-extension -DCMAKE_CXX_FLAGS=-fapplication-extension \
            -DENABLE_CLI=OFF -DENABLE_SHARED=OFF -DENABLE_LIBNUMA=OFF -DENABLE_ASSEMBLY="$asm" \
            -DENABLE_NEON_DOTPROD=OFF -DENABLE_SVE=OFF -DENABLE_SVE2=OFF \
            -DASM_FLAGS="-target;$target;-isysroot;$sdk"
        "$cmake" --build "$build" --parallel 6 --target x265-static
    fi
    set -- "$@" "$build/libx265.a"
done

# Preserve output timestamps on no-op builds. Both targets share the same outputs.
copy_changed() {
    if ! cmp -s "$1" "$2"; then
        cp "$1" "$2.tmp"
        mv "$2.tmp" "$2"
    fi
}
copy_changed "$source/source/x265.h" "$out/include/x265.h"
copy_changed "$build/x265_config.h" "$out/include/x265_config.h"
if [ "$#" -gt 1 ]; then
    xcrun lipo -create "$@" -output "$cache/universal.a"
    set -- "$cache/universal.a"
fi
copy_changed "$1" "$out/lib/libx265.a"
