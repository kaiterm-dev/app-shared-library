import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    id("com.android.kotlin.multiplatform.library")
    alias(libs.plugins.jetbrains.kotlin.plugin.serialization)
}

kotlin {
    val mariadbFramework = project.layout.projectDirectory.dir("../apple/MariaDBConnectorC.xcframework")
    val sharedXCFramework = XCFramework("KaiTermShared")
    android {
        namespace = "dev.kaiterm.shared"
        compileSdk = 37
        withHostTest {}
    }
    if (rootProject.projectDir == projectDir.parentFile) {
        listOf(iosArm64(), iosSimulatorArm64(), iosX64()).forEach { target ->
            val slice = if (target.name == "iosArm64") "ios-arm64" else "ios-arm64_x86_64-simulator"
            val framework = mariadbFramework.dir(slice)
            target.compilations.getByName("main").cinterops.create("mariadb") {
                definitionFile.set(project.file("src/nativeInterop/cinterop/mariadb.def"))
                compilerOpts("-I${framework.dir("Headers").asFile.absolutePath}")
            }
            target.binaries.framework {
                baseName = "KaiTermShared"
                isStatic = true
                val library = if (target.name == "iosArm64") "MariaDBConnectorC-iphoneos-arm64.a" else "MariaDBConnectorC-iphonesimulator.a"
                linkerOpts("-force_load", framework.file(library).asFile.absolutePath)
                sharedXCFramework.add(this)
            }
        }
    }

    sourceSets {
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.core)
            implementation(libs.kotlinx.serialization.json)
        }
        androidMain { kotlin.srcDir("src/jvmSharedMain/kotlin") }
        androidMain.dependencies {
            implementation("org.mariadb.jdbc:mariadb-java-client:4.0.0")
            implementation(libs.kotlinx.coroutines.android)
            implementation(project(":native:ssh2"))
        }
    }
}
