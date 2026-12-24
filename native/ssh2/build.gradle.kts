plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "dev.kaiterm.libssh2.ssh"
    compileSdk = 37

    defaultConfig {
        minSdk = 28
        ndk {
            abiFilters.addAll(listOf("arm64-v8a", "x86_64"))
        }
    }

    externalNativeBuild {
        cmake {
            path = file("../../shared/src/androidMain/cpp/CMakeLists.txt")
        }
    }
}
