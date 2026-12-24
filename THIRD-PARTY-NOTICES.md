# Third-party notices

The shared library uses the components below. Each stays under its own license. [BUILD.md](https://github.com/kaiterm-dev/app-shared-library/blob/master/BUILD.md) lists the sources and the commands that build them.

| Component | Used in | License |
| --- | --- | --- |
| libssh2 1.11.1 | `shared/src/*/cpp`, `apple/LibSSH2.xcframework` | [BSD 3-Clause](https://github.com/kaiterm-dev/app-shared-library/blob/master/licenses/libssh2.txt) |
| OpenSSL 3.5 | Built into the libraries above and `apple/MariaDBConnectorC.xcframework` | [Apache 2.0](https://github.com/kaiterm-dev/app-shared-library/blob/master/licenses/Apache-2.0.txt) |
| [MariaDB Connector/C](https://github.com/mariadb-corporation/mariadb-connector-c) 3.4 | `apple/MariaDBConnectorC.xcframework`, `apple/KaiTermShared.xcframework` | [LGPL 2.1 or later](https://github.com/kaiterm-dev/app-shared-library/blob/master/licenses/LGPL-2.1.txt) |
| Termux terminal emulator v0.118.3 PTY bridge | `shared/src/androidMain/cpp/termux.c` (Android only) | See the header of the file and the [Termux license](https://github.com/termux/termux-app/blob/v0.118.3/LICENSE.md) |
| Kotlin standard library and kotlinx libraries | `apple/KaiTermShared.xcframework` | [Apache 2.0](https://github.com/kaiterm-dev/app-shared-library/blob/master/licenses/Apache-2.0.txt) |

Libraries downloaded by Gradle are listed in the notices of the [desktop app](https://github.com/kaiterm-dev/app-desktop/blob/master/THIRD-PARTY-NOTICES.md).
