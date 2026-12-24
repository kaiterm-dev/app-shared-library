# KaiTerm shared library

Shared Kotlin Multiplatform code and native SSH transports for the KaiTerm desktop and mobile apps.

All apps use libssh2 1.11.1 built against OpenSSL 3.5.10. The compiled libraries are
not in this repository. Build them once before you build an app.

## Build

The apps build this library as part of their own build. [BUILD.md](https://github.com/kaiterm-dev/app-shared-library/blob/master/BUILD.md) has the commands for the native libraries.

## Test

Run the shared tests from the desktop checkout:

```sh
cd ../app-desktop
./gradlew :shared:jvmTest
```

## License

This library is free software under the [GNU General Public License version 3](https://github.com/kaiterm-dev/app-shared-library/blob/master/LICENSE), with an [additional permission](https://github.com/kaiterm-dev/app-shared-library/blob/master/LICENSE-EXCEPTION.md) for pty4j and the Java runtime. Included components keep their own licenses, listed in the [third-party notices](https://github.com/kaiterm-dev/app-shared-library/blob/master/THIRD-PARTY-NOTICES.md).

Outside pull requests are not accepted for now. See [Contributing](https://github.com/kaiterm-dev/app-desktop/blob/master/CONTRIBUTING.md).
