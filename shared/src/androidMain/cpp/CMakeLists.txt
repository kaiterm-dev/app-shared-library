cmake_minimum_required(VERSION 3.22.1)
project("ssh2-jni")

set(KAITERM_LIBSSH2_VERSION "1.11.1")
set(KAITERM_LIBSSH2_VERSION_NUM "0x010b01")

# Canonical JNI glue lives under jvmSharedMain (shared with the JVM desktop build's own native
# task) rather than a per-platform copy -- see shared/src/jvmSharedMain/cpp/ssh2-jni.cpp.
set(KAITERM_SHARED_CPP_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../jvmSharedMain/cpp)

# Set the include directories
include_directories(${KAITERM_SHARED_CPP_DIR}/include)

# Define the paths for the libraries based on ABI
set(LIB_DIR ${CMAKE_CURRENT_SOURCE_DIR}/lib/${ANDROID_ABI})

# Import libssh2
add_library(ssh2 STATIC IMPORTED)
set_target_properties(ssh2 PROPERTIES
    IMPORTED_LOCATION ${LIB_DIR}/libssh2.a
)

# Import libcrypto
add_library(crypto STATIC IMPORTED)
set_target_properties(crypto PROPERTIES
    IMPORTED_LOCATION ${LIB_DIR}/libcrypto.a
)

# Create the JNI wrapper library
add_library(ssh2-jni SHARED ${KAITERM_SHARED_CPP_DIR}/ssh2-jni.cpp)
target_compile_definitions(ssh2-jni PRIVATE KAITERM_EXPECTED_LIBSSH2_VERSION_NUM=${KAITERM_LIBSSH2_VERSION_NUM})

# Termux's published libtermux.so is linked for 4 KB pages. Build the small
# upstream PTY JNI bridge with the current NDK so the APK supports 16 KB pages.
add_library(termux SHARED termux.c)
target_compile_options(termux PRIVATE -std=c11 -Wall -Wextra -Os)
target_link_options(termux PRIVATE "-Wl,-z,max-page-size=16384")

# Link the imported libraries and log library
target_link_libraries(ssh2-jni
    ssh2
    crypto
    log
    dl
)
