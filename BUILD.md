# Build the KaiTerm shared library

The apps build the Kotlin code of this library themselves. The native libraries it uses are not in the repository, so build them once with the commands on this page, and again when a version below changes. Then follow the BUILD.md of the [desktop](https://github.com/kaiterm-dev/app-desktop/blob/master/BUILD.md), [Android](https://github.com/kaiterm-dev/app-android/blob/master/BUILD.md), or [iPhone and iPad](https://github.com/kaiterm-dev/app-ios/blob/master/BUILD.md) app, and check this repository out next to it as `shared-library`.

| App | Sections to follow |
| --- | --- |
| Desktop | [Sources](#sources) and [Desktop](#desktop) |
| Android | [Sources](#sources) and [Android](#android) |
| iPhone and iPad | [Sources](#sources), [iPhone and iPad](#iphone-and-ipad), and [KaiTermShared.xcframework](#kaitermsharedxcframework) |

## Sources

| Source | SHA-256 |
| --- | --- |
| [OpenSSL 3.5.10](https://github.com/openssl/openssl/releases/download/openssl-3.5.10/openssl-3.5.10.tar.gz) | `809c73022dfbda5dc7c6c6908cb838d59cbbace61c02f4e6b5cbf0b3c456ca03` |
| [libssh2 1.11.1](https://github.com/libssh2/libssh2/releases/download/libssh2-1.11.1/libssh2-1.11.1.tar.gz) | `d9ec76cbe34db98eec3539fe2c899d26b0c837cb3eb466a56b0f109cabf658f7` |
| [MariaDB Connector/C 3.4.12](https://github.com/mariadb-corporation/mariadb-connector-c/archive/refs/tags/v3.4.12.tar.gz) | `afcd5365edf3e50cf008bc83ad75e16f414229636560d963d5bbbe08a6bf5a65` |

All sources are used unmodified. The commands need CMake, Ninja, `make`, and Perl. Run them from the root of this repository, and repeat them for each target. Set these first, and unpack a fresh copy of the sources for every target:

```sh
ROOT="$PWD"
WORK="$(mktemp -d)"   # unpack the sources here
OUT="$WORK/out"       # OpenSSL, libssh2, and MariaDB are installed here
```

## Desktop

Build on the matching system. On a Mac, build both `macos-arm64` and `macos-x86_64`, because the app is universal. On Windows, use an MSYS2 UCRT64 shell and add `-G "MSYS Makefiles"` to the first `cmake` command.

| `TARGET` | `NAME` |
| --- | --- |
| `darwin64-arm64-cc` | `macos-arm64` |
| `darwin64-x86_64-cc` | `macos-x86_64` |
| `linux-x86_64` | `linux-x86_64` |
| `linux-aarch64` | `linux-arm64` |
| `mingw64` | `windows-x86_64` |

```sh
TARGET=darwin64-arm64-cc
NAME=macos-arm64

cd "$WORK/openssl-3.5.10"
./Configure "$TARGET" no-shared no-tests no-legacy --prefix="$OUT" --openssldir="$OUT" --libdir=lib
make -j8 build_libs
make install_dev install_engines install_modules

cmake -S "$WORK/libssh2-1.11.1" -B "$WORK/libssh2-build" -DCMAKE_BUILD_TYPE=Release \
  -DCRYPTO_BACKEND=OpenSSL -DOPENSSL_ROOT_DIR="$OUT" -DBUILD_SHARED_LIBS=OFF -DBUILD_TESTING=OFF \
  -DBUILD_EXAMPLES=OFF -DENABLE_ZLIB_COMPRESSION=OFF -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
  -DCMAKE_INSTALL_PREFIX="$OUT"
cmake --build "$WORK/libssh2-build"
cmake --install "$WORK/libssh2-build"

mkdir -p "$ROOT/shared/src/jvmSharedMain/cpp/lib/$NAME"
cp "$OUT/lib/libssh2.a" "$OUT/lib/libcrypto.a" "$ROOT/shared/src/jvmSharedMain/cpp/lib/$NAME/"
```

To build `macos-x86_64` on an Apple Silicon Mac, also add `-DCMAKE_OSX_ARCHITECTURES=x86_64` to the first `cmake` command.

## Android

Build both targets, with NDK 28.2.13676358 for API level 28.

| `TARGET` | `ABI` |
| --- | --- |
| `android-arm64` | `arm64-v8a` |
| `android-x86_64` | `x86_64` |

```sh
TARGET=android-arm64
ABI=arm64-v8a
export ANDROID_NDK_ROOT="$ANDROID_HOME/ndk/28.2.13676358"
PATH="$(echo "$ANDROID_NDK_ROOT"/toolchains/llvm/prebuilt/*/bin):$PATH"

cd "$WORK/openssl-3.5.10"
./Configure "$TARGET" -D__ANDROID_API__=28 no-shared no-tests no-apps no-docs \
  --prefix="$OUT" --openssldir="$OUT/ssl" --libdir=lib
make -j8
make install_sw

cmake -S "$WORK/libssh2-1.11.1" -B "$WORK/libssh2-build" -G Ninja -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_ROOT/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI="$ABI" -DANDROID_PLATFORM=android-28 -DCMAKE_INSTALL_PREFIX="$OUT" \
  -DOPENSSL_CRYPTO_LIBRARY="$OUT/lib/libcrypto.a" -DOPENSSL_INCLUDE_DIR="$OUT/include" \
  -DBUILD_SHARED_LIBS=OFF -DBUILD_EXAMPLES=OFF -DBUILD_TESTING=OFF \
  -DENABLE_ZLIB_COMPRESSION=OFF -DCRYPTO_BACKEND=OpenSSL
cmake --build "$WORK/libssh2-build"
cmake --install "$WORK/libssh2-build"

mkdir -p "$ROOT/shared/src/androidMain/cpp/lib/$ABI"
cp "$OUT/lib/libssh2.a" "$OUT/lib/libcrypto.a" "$ROOT/shared/src/androidMain/cpp/lib/$ABI/"
```

## iPhone and iPad

`LibSSH2.xcframework` and `MariaDBConnectorC.xcframework` each hold a device library and a simulator library for two processors, so build these three slices:

| `SLICE` | `TARGET` | `SDK` | `ARCH` | `MINIMUM` |
| --- | --- | --- | --- | --- |
| `device` | `ios64-xcrun` | `iphoneos` | `arm64` | `-mios-version-min=17.0` |
| `sim-arm64` | `iossimulator-arm64-xcrun` | `iphonesimulator` | `arm64` | `-mios-simulator-version-min=17.0` |
| `sim-x86_64` | `iossimulator-xcrun` | `iphonesimulator` | `x86_64` | `-mios-simulator-version-min=17.0` |

```sh
SLICE=device
TARGET=ios64-xcrun
SDK=iphoneos
ARCH=arm64
MINIMUM=-mios-version-min=17.0
OUT="$WORK/$SLICE"

cd "$WORK/openssl-3.5.10"
CFLAGS="-O3 -arch $ARCH" LDFLAGS="-arch $ARCH" ./Configure "$TARGET" no-shared no-tests no-apps no-docs \
  --prefix="$OUT" --openssldir="$OUT/ssl" "$MINIMUM"
make -j8
make install_sw

cmake -S "$WORK/libssh2-1.11.1" -B "$WORK/libssh2-$SLICE" -G Ninja -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_SYSTEM_NAME=iOS -DCMAKE_OSX_SYSROOT="$SDK" -DCMAKE_OSX_ARCHITECTURES="$ARCH" \
  -DCMAKE_OSX_DEPLOYMENT_TARGET=17.0 -DCMAKE_INSTALL_PREFIX="$OUT" -DOPENSSL_ROOT_DIR="$OUT" \
  -DOPENSSL_CRYPTO_LIBRARY="$OUT/lib/libcrypto.a" -DOPENSSL_INCLUDE_DIR="$OUT/include" \
  -DBUILD_SHARED_LIBS=OFF -DBUILD_EXAMPLES=OFF -DBUILD_TESTING=OFF \
  -DENABLE_ZLIB_COMPRESSION=OFF -DCRYPTO_BACKEND=OpenSSL
cmake --build "$WORK/libssh2-$SLICE"
cmake --install "$WORK/libssh2-$SLICE"

cmake -S "$WORK/mariadb-connector-c-3.4.12" -B "$WORK/mariadb-$SLICE" -G Ninja -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_SYSTEM_NAME=iOS -DCMAKE_OSX_SYSROOT="$SDK" -DCMAKE_OSX_ARCHITECTURES="$ARCH" \
  -DCMAKE_OSX_DEPLOYMENT_TARGET=17.0 -DCMAKE_INSTALL_PREFIX="$OUT" -DINSTALL_LAYOUT=DEFAULT \
  -DOPENSSL_ROOT_DIR="$OUT" -DOPENSSL_SSL_LIBRARY="$OUT/lib/libssl.a" \
  -DOPENSSL_CRYPTO_LIBRARY="$OUT/lib/libcrypto.a" -DOPENSSL_INCLUDE_DIR="$OUT/include" \
  -DWITH_SSL=OPENSSL -DWITH_EXTERNAL_ZLIB=OFF -DWITH_ICONV=OFF -DWITH_CURL=OFF \
  -DWITH_SQLITE=OFF -DWITH_DYNCOL=OFF -DWITH_UNIT_TESTS=OFF -DWITH_MSI=OFF \
  -DCLIENT_PLUGIN_DIALOG=STATIC -DCLIENT_PLUGIN_CACHING_SHA2_PASSWORD=STATIC \
  -DCLIENT_PLUGIN_SHA256_PASSWORD=STATIC -DCLIENT_PLUGIN_ED25519=OFF -DREMOTEIO_PLUGIN_TYPE=OFF
cmake --build "$WORK/mariadb-$SLICE"
cmake --install "$WORK/mariadb-$SLICE"

xcrun libtool -static -o "$OUT/LibSSH2.a" "$OUT/lib/libssh2.a" "$OUT/lib/libcrypto.a"
xcrun libtool -static -o "$OUT/MariaDBConnectorC.a" \
  "$OUT/lib/mariadb/libmariadbclient.a" "$OUT/lib/libssl.a" "$OUT/lib/libcrypto.a"
```

Then join the slices. If `apple` already has these two frameworks, move them away first, because `xcodebuild` does not replace them:

```sh
cd "$ROOT"
mkdir -p "$WORK/simulator" "$WORK/ssh2-headers" "$WORK/mariadb-headers"
for library in LibSSH2 MariaDBConnectorC; do
  xcrun lipo -create "$WORK/sim-arm64/$library.a" "$WORK/sim-x86_64/$library.a" -output "$WORK/simulator/$library.a"
done
# The app and the Gradle build look for these file names.
cp "$WORK/device/LibSSH2.a" "$WORK/LibSSH2-iphoneos-arm64.a"
cp "$WORK/simulator/LibSSH2.a" "$WORK/LibSSH2-iphonesimulator.a"
cp "$WORK/device/MariaDBConnectorC.a" "$WORK/MariaDBConnectorC-iphoneos-arm64.a"
cp "$WORK/simulator/MariaDBConnectorC.a" "$WORK/MariaDBConnectorC-iphonesimulator.a"

cp "$WORK"/device/include/libssh2*.h "$WORK/ssh2-headers/"
cp apple/module.modulemap "$WORK/ssh2-headers/module.modulemap"
cp -R "$WORK/device/include/mariadb/." "$WORK/mariadb-headers/"
cp apple/mariadb.module.modulemap "$WORK/mariadb-headers/module.modulemap"

xcodebuild -create-xcframework \
  -library "$WORK/LibSSH2-iphoneos-arm64.a" -headers "$WORK/ssh2-headers" \
  -library "$WORK/LibSSH2-iphonesimulator.a" -headers "$WORK/ssh2-headers" \
  -output apple/LibSSH2.xcframework
xcodebuild -create-xcframework \
  -library "$WORK/MariaDBConnectorC-iphoneos-arm64.a" -headers "$WORK/mariadb-headers" \
  -library "$WORK/MariaDBConnectorC-iphonesimulator.a" -headers "$WORK/mariadb-headers" \
  -output apple/MariaDBConnectorC.xcframework
```

### KaiTermShared.xcframework

This framework holds the Kotlin code of this repository together with MariaDB Connector/C. Build it after the two frameworks above, and again after a change to `shared/src/commonMain` or to `MariaDBConnectorC.xcframework`. It needs macOS with Xcode and the Android SDK, with `ANDROID_HOME` set.

```sh
./gradlew --no-configuration-cache :shared:assembleKaiTermSharedReleaseXCFramework
rm -rf apple/KaiTermShared.xcframework
cp -R shared/build/XCFrameworks/release/KaiTermShared.xcframework apple/

for slice in ios-arm64:iphoneos-arm64 ios-arm64_x86_64-simulator:iphonesimulator; do
  framework="apple/KaiTermShared.xcframework/${slice%%:*}/KaiTermShared.framework/KaiTermShared"
  mariadb="apple/MariaDBConnectorC.xcframework/${slice%%:*}/MariaDBConnectorC-${slice##*:}.a"
  xcrun libtool -static -o "$framework.merged" "$framework" "$mariadb"
  mv "$framework.merged" "$framework"
done
```
