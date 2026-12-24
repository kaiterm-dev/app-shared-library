#include <jni.h>

#ifdef __ANDROID__
#include <android/log.h>
#else
#include <cstdio>
#endif
#ifdef _WIN32
// Windows (MinGW-w64): Winsock instead of BSD sockets. Socket handles stay `int` in this file (Windows
// socket handles are 32-bit significant), converted at the Winsock boundary below.
#include <winsock2.h>
#include <ws2tcpip.h>
#else
#include <arpa/inet.h>
#include <fcntl.h>
#include <netdb.h>
#include <netinet/tcp.h>
#include <sys/socket.h>
#include <unistd.h>
#endif
#include <libssh2.h>
#include <libssh2_sftp.h>
#include <sys/stat.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <cctype>
#include <cstring>
#include <mutex>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

// Canonical JNI glue, shared by both the Android build (:native:ssh2, real logcat via
// __android_log_print) and the JVM desktop build (:shared's desktop native task, stderr logging:
// non-Android platforms have no logcat, but stdout/stderr is universally visible via the launching
// process either way).
#define LOG_TAG "KaiTerm-SSH2"
#ifdef __ANDROID__
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#else
#define LOGD(...) (fprintf(stderr, "D/" LOG_TAG ": " __VA_ARGS__), fprintf(stderr, "\n"))
#define LOGI(...) (fprintf(stderr, "I/" LOG_TAG ": " __VA_ARGS__), fprintf(stderr, "\n"))
#define LOGE(...) (fprintf(stderr, "E/" LOG_TAG ": " __VA_ARGS__), fprintf(stderr, "\n"))
#endif

#ifndef KAITERM_EXPECTED_LIBSSH2_VERSION_NUM
#define KAITERM_EXPECTED_LIBSSH2_VERSION_NUM 0x010b01
#endif

#if LIBSSH2_VERSION_NUM != KAITERM_EXPECTED_LIBSSH2_VERSION_NUM
#error "KaiTerm mobile must be built with the pinned libssh2 version."
#endif

#ifdef _WIN32
#ifndef TCP_KEEPIDLE
#define TCP_KEEPIDLE 3
#endif
#ifndef TCP_KEEPCNT
#define TCP_KEEPCNT 16
#endif
#ifndef TCP_KEEPINTVL
#define TCP_KEEPINTVL 17
#endif
static int lastSocketError() { return WSAGetLastError(); }
static bool isWouldBlock(int error) { return error == WSAEWOULDBLOCK || error == WSAEINTR; }
static bool isInProgress(int error) { return error == WSAEWOULDBLOCK; }
static const int connectTimedOutError = WSAETIMEDOUT;
static std::string socketErrorText(int error) { return "Winsock error " + std::to_string(error); }
static void setNonBlocking(int fd, bool enable) {
    u_long mode = enable ? 1 : 0;
    ioctlsocket(static_cast<SOCKET>(fd), FIONBIO, &mode);
}
static void closeSocketFd(int fd) { closesocket(static_cast<SOCKET>(fd)); }
static const int kNoSignal = 0;       // no MSG_NOSIGNAL / SIGPIPE on Windows
static const int kShutdownBoth = SD_BOTH;
// socketpair() equivalent: a connected loopback TCP pair.
static int makeSocketPair(int pair[2]) {
    SOCKET listener = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (listener == INVALID_SOCKET) return -1;
    sockaddr_in address{};
    address.sin_family = AF_INET;
    address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    address.sin_port = 0;
    int length = sizeof(address);
    SOCKET client = INVALID_SOCKET;
    SOCKET server = INVALID_SOCKET;
    if (bind(listener, reinterpret_cast<sockaddr*>(&address), sizeof(address)) == 0 &&
        listen(listener, 1) == 0 &&
        getsockname(listener, reinterpret_cast<sockaddr*>(&address), &length) == 0) {
        client = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
        if (client != INVALID_SOCKET && connect(client, reinterpret_cast<sockaddr*>(&address), sizeof(address)) == 0) {
            server = accept(listener, nullptr, nullptr);
        }
    }
    closesocket(listener);
    if (server == INVALID_SOCKET) {
        if (client != INVALID_SOCKET) closesocket(client);
        return -1;
    }
    BOOL noDelay = TRUE;
    setsockopt(client, IPPROTO_TCP, TCP_NODELAY, reinterpret_cast<const char*>(&noDelay), sizeof(noDelay));
    setsockopt(server, IPPROTO_TCP, TCP_NODELAY, reinterpret_cast<const char*>(&noDelay), sizeof(noDelay));
    pair[0] = static_cast<int>(server);
    pair[1] = static_cast<int>(client);
    return 0;
}
#else
static int lastSocketError() { return errno; }
static bool isWouldBlock(int error) { return error == EINTR || error == EWOULDBLOCK || error == EAGAIN; }
static bool isInProgress(int error) { return error == EINPROGRESS; }
static const int connectTimedOutError = ETIMEDOUT;
static std::string socketErrorText(int error) { return std::strerror(error); }
static void setNonBlocking(int fd, bool enable) {
    int flags = fcntl(fd, F_GETFL, 0);
    fcntl(fd, F_SETFL, enable ? (flags | O_NONBLOCK) : (flags & ~O_NONBLOCK));
}
static void closeSocketFd(int fd) { close(fd); }
#ifdef MSG_NOSIGNAL
static const int kNoSignal = MSG_NOSIGNAL;
#else
static const int kNoSignal = 0;
#endif
static const int kShutdownBoth = SHUT_RDWR;
static int makeSocketPair(int pair[2]) { return socketpair(AF_UNIX, SOCK_STREAM, 0, pair); }
#endif

struct ProxyBridge;

struct NativeSession {
    LIBSSH2_SESSION* handle = nullptr;
    int socketFd = -1;
    int addressFamily = AF_UNSPEC;
    long timeoutMillis = 30000;
    // OpenSSH ServerAliveInterval / ServerAliveCountMax; an interval of 0 turns SSH keepalives off.
    int keepaliveInterval = 30;
    int keepaliveCountMax = 3;
    std::string agentPath;
    std::string error;
    ProxyBridge* proxy = nullptr;
    std::mutex ioMutex;
    std::chrono::steady_clock::time_point lastReceived = std::chrono::steady_clock::now();
    std::chrono::steady_clock::time_point lastChannelRead = std::chrono::steady_clock::now();
};

struct ProxyBridge {
    LIBSSH2_SESSION* session = nullptr;
    LIBSSH2_CHANNEL* channel = nullptr;
    int socketFd = -1;
    int targetFd = -1;
    int pumpFd = -1;
    std::thread thread;
    std::atomic<bool> stopping{false};
};

struct NativeSftp {
    NativeSession* session = nullptr;
    LIBSSH2_SFTP* handle = nullptr;
};

struct NativeSftpFile {
    NativeSftp* sftp = nullptr;
    LIBSSH2_SFTP_HANDLE* handle = nullptr;
};

struct NativeChannel {
    NativeSession* session = nullptr;
    LIBSSH2_CHANNEL* handle = nullptr;
};

struct NativeListener {
    NativeSession* session = nullptr;
    LIBSSH2_LISTENER* handle = nullptr;
};

static LIBSSH2_RECV_FUNC(receiveSessionData) {
    ssize_t count = recv(socket, static_cast<char*>(buffer), length, flags);
    auto session = static_cast<NativeSession*>(*abstract);
    if (count > 0) {
        session->lastReceived = std::chrono::steady_clock::now();
    } else if (count == 0) {
        LOGE("SSH socket reached EOF session=%p", static_cast<void*>(session));
    } else {
        int error = lastSocketError();
        if (!isWouldBlock(error)) {
            LOGE("SSH socket receive failed session=%p error=%d (%s)", static_cast<void*>(session), error, socketErrorText(error).c_str());
        }
        return isWouldBlock(error) ? -EAGAIN : -error;
    }
    return count;
}

static std::once_flag libssh2InitFlag;

static void ensureLibssh2Initialized() {
    std::call_once(libssh2InitFlag, [] {
#ifdef _WIN32
        WSADATA wsaData;
        WSAStartup(MAKEWORD(2, 2), &wsaData);
#endif
        int rc = libssh2_init(0);
        LOGI("Initialized libssh2 %s rc=%d", libssh2_version(0), rc);
    });
}

static std::string stringFromJString(JNIEnv* env, jstring value) {
    if (value == nullptr) return "";
    const char* chars = env->GetStringUTFChars(value, nullptr);
    std::string result = chars == nullptr ? "" : chars;
    if (chars != nullptr) env->ReleaseStringUTFChars(value, chars);
    return result;
}

static std::vector<std::string> stringArrayFromJObjectArray(JNIEnv* env, jobjectArray values) {
    std::vector<std::string> result;
    if (values == nullptr) return result;
    jsize length = env->GetArrayLength(values);
    result.reserve(length);
    for (jsize index = 0; index < length; index++) {
        auto value = static_cast<jstring>(env->GetObjectArrayElement(values, index));
        result.push_back(stringFromJString(env, value));
        env->DeleteLocalRef(value);
    }
    return result;
}

static jobjectArray stringVectorToJArray(JNIEnv* env, const std::vector<std::string>& values) {
    jclass stringClass = env->FindClass("java/lang/String");
    jobjectArray result = env->NewObjectArray(static_cast<jsize>(values.size()), stringClass, nullptr);
    for (jsize index = 0; index < static_cast<jsize>(values.size()); index++) {
        jstring value = env->NewStringUTF(values[static_cast<size_t>(index)].c_str());
        env->SetObjectArrayElement(result, index, value);
        env->DeleteLocalRef(value);
    }
    return result;
}

static std::string normalizedOptionName(const std::string& value) {
    std::string normalized;
    normalized.reserve(value.size());
    for (char character : value) {
        if (character != '-' && character != '_') {
            normalized.push_back(static_cast<char>(std::tolower(static_cast<unsigned char>(character))));
        }
    }
    return normalized;
}

static int parseBooleanOption(const std::string& value) {
    std::string normalized = normalizedOptionName(value);
    if (normalized == "yes" || normalized == "true" || normalized == "on" || normalized == "1") return 1;
    if (normalized == "no" || normalized == "false" || normalized == "off" || normalized == "0" || normalized == "none") return 0;
    return -1;
}

static std::string sessionError(LIBSSH2_SESSION* session, const std::string& fallback) {
    if (session == nullptr) return fallback;
    char* message = nullptr;
    int length = 0;
    libssh2_session_last_error(session, &message, &length, 0);
    return message != nullptr && length > 0 ? std::string(message, static_cast<size_t>(length)) : fallback;
}

static std::string sftpErrorMessage(NativeSftp* sftp, const std::string& fallback) {
    if (sftp == nullptr) return fallback;
    switch (libssh2_sftp_last_error(sftp->handle)) {
        case LIBSSH2_FX_NO_SUCH_FILE: return fallback + " The path does not exist.";
        case LIBSSH2_FX_PERMISSION_DENIED: return fallback + " Permission denied.";
        case LIBSSH2_FX_FILE_ALREADY_EXISTS: return fallback + " A file with that name already exists.";
        case LIBSSH2_FX_DIR_NOT_EMPTY: return fallback + " The directory is not empty.";
        case LIBSSH2_FX_NO_SPACE_ON_FILESYSTEM: return fallback + " There is no space left on the remote filesystem.";
        default: return sessionError(sftp->session->handle, fallback);
    }
}

static void setError(NativeSession* session, const std::string& message) {
    if (session != nullptr) session->error = message;
    LOGE("%s", message.c_str());
}

static void closeFd(int& fd) {
    if (fd >= 0) {
        closeSocketFd(fd);
        fd = -1;
    }
}

static int connectSocket(const std::string& host, int port, int family, long timeoutMillis, std::string& error) {
    struct addrinfo hints{};
    hints.ai_family = family;
    hints.ai_socktype = SOCK_STREAM;
    hints.ai_protocol = IPPROTO_TCP;
    struct addrinfo* addresses = nullptr;
    std::string service = std::to_string(port);
    int lookupRc = getaddrinfo(host.c_str(), service.c_str(), &hints, &addresses);
    if (lookupRc != 0) {
        error = "DNS lookup failed for " + host + ": " + gai_strerror(lookupRc);
        return -1;
    }

    int connectedFd = -1;
    int lastConnectError = 0;
    for (struct addrinfo* address = addresses; address != nullptr; address = address->ai_next) {
        int fd = socket(address->ai_family, address->ai_socktype, address->ai_protocol);
        if (fd < 0) continue;

        setNonBlocking(fd, true);
        int connectRc = connect(fd, address->ai_addr, static_cast<int>(address->ai_addrlen));
        int connectError = connectRc == 0 ? 0 : lastSocketError();
        if (connectRc != 0 && isInProgress(connectError)) {
            fd_set writeSet;
            FD_ZERO(&writeSet);
            FD_SET(fd, &writeSet);
            struct timeval timeout{};
            timeout.tv_sec = static_cast<decltype(timeout.tv_sec)>(timeoutMillis / 1000);
            timeout.tv_usec = static_cast<decltype(timeout.tv_usec)>((timeoutMillis % 1000) * 1000);
            connectRc = select(fd + 1, nullptr, &writeSet, nullptr, &timeout);
            if (connectRc > 0) {
                int socketError = 0;
                socklen_t errorLength = sizeof(socketError);
                getsockopt(fd, SOL_SOCKET, SO_ERROR, reinterpret_cast<char*>(&socketError), &errorLength);
                connectRc = socketError == 0 ? 0 : -1;
                connectError = socketError;
            } else {
                // select() returns 0 when the wait timed out: that address did not connect, so the next one is tried.
                connectError = connectRc == 0 ? connectTimedOutError : lastSocketError();
                connectRc = -1;
            }
        }
        setNonBlocking(fd, false);
        lastConnectError = connectError;
        if (connectRc == 0) {
            int enabled = 1;
            int interval = 30;
            int probes = 3;
            setsockopt(fd, SOL_SOCKET, SO_KEEPALIVE, reinterpret_cast<const char*>(&enabled), sizeof(enabled));
#ifdef __APPLE__
            // macOS has no TCP_KEEPIDLE; TCP_KEEPALIVE is the BSD equivalent (same semantics: seconds
            // idle before the first keepalive probe).
            setsockopt(fd, IPPROTO_TCP, TCP_KEEPALIVE, &interval, sizeof(interval));
#else
            setsockopt(fd, IPPROTO_TCP, TCP_KEEPIDLE, reinterpret_cast<const char*>(&interval), sizeof(interval));
#endif
            setsockopt(fd, IPPROTO_TCP, TCP_KEEPINTVL, reinterpret_cast<const char*>(&interval), sizeof(interval));
            setsockopt(fd, IPPROTO_TCP, TCP_KEEPCNT, reinterpret_cast<const char*>(&probes), sizeof(probes));
            connectedFd = fd;
            break;
        }
        closeSocketFd(fd);
    }
    freeaddrinfo(addresses);

    if (connectedFd < 0) {
        error = "Connection to " + host + ":" + std::to_string(port) + " failed: " + socketErrorText(lastConnectError);
    }
    return connectedFd;
}

static int waitSocket(int fd, LIBSSH2_SESSION* session, long timeoutMillis) {
    int directions = libssh2_session_block_directions(session);
    fd_set readSet;
    fd_set writeSet;
    FD_ZERO(&readSet);
    FD_ZERO(&writeSet);
    if ((directions & LIBSSH2_SESSION_BLOCK_INBOUND) != 0) FD_SET(fd, &readSet);
    if ((directions & LIBSSH2_SESSION_BLOCK_OUTBOUND) != 0) FD_SET(fd, &writeSet);
    struct timeval timeout{};
    timeout.tv_sec = static_cast<decltype(timeout.tv_sec)>(timeoutMillis / 1000);
    timeout.tv_usec = static_cast<decltype(timeout.tv_usec)>((timeoutMillis % 1000) * 1000);
    return select(fd + 1, &readSet, &writeSet, nullptr, &timeout);
}

template <typename Operation>
static int runBlocking(int fd, LIBSSH2_SESSION* session, long timeoutMillis, Operation operation) {
    int rc;
    do {
        rc = operation();
        if (rc == LIBSSH2_ERROR_EAGAIN && waitSocket(fd, session, timeoutMillis) <= 0) return LIBSSH2_ERROR_TIMEOUT;
    } while (rc == LIBSSH2_ERROR_EAGAIN);
    return rc;
}

template <typename Pointer, typename Operation>
static Pointer* runBlockingPointer(int fd, LIBSSH2_SESSION* session, long timeoutMillis, Operation operation) {
    Pointer* result;
    do {
        result = operation();
        if (result == nullptr && libssh2_session_last_errno(session) == LIBSSH2_ERROR_EAGAIN &&
            waitSocket(fd, session, timeoutMillis) <= 0) {
            return nullptr;
        }
    } while (result == nullptr && libssh2_session_last_errno(session) == LIBSSH2_ERROR_EAGAIN);
    return result;
}

// SHA-256 of the server's host key as lowercase hex pairs separated by colons, or empty when unavailable.
static std::string hostKeyFingerprint(LIBSSH2_SESSION* session) {
    const unsigned char* hash = session == nullptr ? nullptr :
        reinterpret_cast<const unsigned char*>(libssh2_hostkey_hash(session, LIBSSH2_HOSTKEY_HASH_SHA256));
    if (hash == nullptr) return "";
    std::ostringstream fingerprint;
    fingerprint << std::hex;
    for (size_t index = 0; index < 32; index++) {
        if (index > 0) fingerprint << ':';
        fingerprint.width(2);
        fingerprint.fill('0');
        fingerprint << static_cast<unsigned int>(hash[index]);
    }
    return fingerprint.str();
}

static int applyMethodPreference(LIBSSH2_SESSION* session, int method, const std::string& value) {
    return libssh2_session_method_pref(session, method, value.c_str());
}

static int applyOptions(
    NativeSession* nativeSession,
    LIBSSH2_SESSION* session,
    const std::vector<std::string>& names,
    const std::vector<std::string>& values
) {
    if (names.size() != values.size()) {
        setError(nativeSession, "SSH option names and values did not match.");
        return -1;
    }
    for (size_t index = 0; index < names.size(); index++) {
        const std::string name = normalizedOptionName(names[index]);
        const std::string& value = values[index];
        int rc = 0;
        if (name == "cipherscs") rc = applyMethodPreference(session, LIBSSH2_METHOD_CRYPT_CS, value);
        else if (name == "cipherssc") rc = applyMethodPreference(session, LIBSSH2_METHOD_CRYPT_SC, value);
        else if (name == "keyexchange") rc = applyMethodPreference(session, LIBSSH2_METHOD_KEX, value);
        else if (name == "hostkeys" || name == "publickeyacceptedtypes") rc = applyMethodPreference(session, LIBSSH2_METHOD_HOSTKEY, value);
        else if (name == "hmaccs") rc = applyMethodPreference(session, LIBSSH2_METHOD_MAC_CS, value);
        else if (name == "hmacsc") rc = applyMethodPreference(session, LIBSSH2_METHOD_MAC_SC, value);
        else if (name == "timeout") nativeSession->timeoutMillis = std::max(1L, std::strtol(value.c_str(), nullptr, 10)) * 1000;
        else if (name == "addressfamily") {
            std::string family = normalizedOptionName(value);
            nativeSession->addressFamily = family == "inet" || family == "ipv4" ? AF_INET :
                (family == "inet6" || family == "ipv6" ? AF_INET6 : AF_UNSPEC);
        } else if (name == "compression") {
            int enabled = parseBooleanOption(value);
            if (enabled < 0) rc = -1;
            else rc = libssh2_session_flag(session, LIBSSH2_FLAG_COMPRESS, enabled);
        } else if (name == "serveraliveinterval") {
            nativeSession->keepaliveInterval = static_cast<int>(std::max(0L, std::strtol(value.c_str(), nullptr, 10)));
        } else if (name == "serveralivecountmax") {
            nativeSession->keepaliveCountMax = static_cast<int>(std::max(1L, std::strtol(value.c_str(), nullptr, 10)));
        } else if (name == "identityagent") {
            // A socket path (or Windows pipe); "none" and SSH_AUTH_SOCK keep the default lookup.
            if (value != "none" && value != "SSH_AUTH_SOCK" && value != "$SSH_AUTH_SOCK") nativeSession->agentPath = value;
        } else if (
            name == "knownhosts" || name == "knownhostsfile" || name == "userknownhostsfile" ||
            name == "globalknownhosts" || name == "globalknownhostsfile" || name == "stricthostkeychecking" ||
            name == "passwordauth" || name == "pubkeyauth" || name == "kbdintauth" ||
            name == "identitiesonly" || name == "identityfile" ||
            name == "processconfig" || name == "nodelay" || name == "logverbosity"
        ) {
            rc = 0;
        } else {
            setError(nativeSession, "SSH option is not supported by libssh2: " + names[index] + ".");
            return -1;
        }
        if (rc != 0) {
            setError(nativeSession, "Failed to apply SSH option " + names[index] + ".");
            return rc;
        }
    }
    return 0;
}

static int authenticatePassword(
    int fd,
    LIBSSH2_SESSION* session,
    long timeoutMillis,
    const std::string& user,
    const std::string& password
) {
    return runBlocking(fd, session, timeoutMillis, [&] {
        return libssh2_userauth_password_ex(
            session,
            user.c_str(), static_cast<unsigned int>(user.size()),
            password.c_str(), static_cast<unsigned int>(password.size()),
            nullptr
        );
    });
}

static int authenticatePublicKey(
    int fd,
    LIBSSH2_SESSION* session,
    long timeoutMillis,
    const std::string& user,
    const std::string& privateKey,
    const std::string& passphrase
) {
    return runBlocking(fd, session, timeoutMillis, [&] {
        return libssh2_userauth_publickey_frommemory(
            session,
            user.c_str(), user.size(),
            nullptr, 0,
            privateKey.c_str(), privateKey.size(),
            passphrase.empty() ? nullptr : passphrase.c_str()
        );
    });
}

static int authenticateAgent(
    int fd,
    LIBSSH2_SESSION* session,
    long timeoutMillis,
    const std::string& user,
    const std::string& agentPath = ""
) {
    LIBSSH2_AGENT* agent = libssh2_agent_init(session);
    if (agent == nullptr) return -1;
    if (!agentPath.empty()) libssh2_agent_set_identity_path(agent, agentPath.c_str());
    int rc = runBlocking(fd, session, timeoutMillis, [&] { return libssh2_agent_connect(agent); });
    if (rc == 0) rc = runBlocking(fd, session, timeoutMillis, [&] { return libssh2_agent_list_identities(agent); });
    struct libssh2_agent_publickey* identity = nullptr;
    struct libssh2_agent_publickey* previous = nullptr;
    while (rc == 0 && (rc = libssh2_agent_get_identity(agent, &identity, previous)) == 0) {
        int authRc = runBlocking(fd, session, timeoutMillis, [&] { return libssh2_agent_userauth(agent, user.c_str(), identity); });
        if (authRc == 0) {
            rc = 0;
            break;
        }
        previous = identity;
    }
    libssh2_agent_disconnect(agent);
    libssh2_agent_free(agent);
    return rc;
}

static void pumpProxy(ProxyBridge* bridge) {
    libssh2_session_set_blocking(bridge->session, 0);
    setNonBlocking(bridge->pumpFd, true);
    std::vector<char> socketToChannel;
    std::vector<char> channelToSocket;
    char buffer[32768];

    while (!bridge->stopping.load()) {
        if (socketToChannel.empty()) {
            ssize_t count = recv(bridge->pumpFd, buffer, sizeof(buffer), 0);
            if (count > 0) socketToChannel.assign(buffer, buffer + count);
            else if (count == 0) break;
        }
        if (!socketToChannel.empty()) {
            ssize_t count = libssh2_channel_write(bridge->channel, socketToChannel.data(), socketToChannel.size());
            if (count > 0) socketToChannel.erase(socketToChannel.begin(), socketToChannel.begin() + count);
            else if (count != LIBSSH2_ERROR_EAGAIN) break;
        }
        if (channelToSocket.empty()) {
            ssize_t count = libssh2_channel_read(bridge->channel, buffer, sizeof(buffer));
            if (count > 0) channelToSocket.assign(buffer, buffer + count);
            else if (count != LIBSSH2_ERROR_EAGAIN && count != 0) break;
        }
        if (!channelToSocket.empty()) {
            ssize_t count = send(bridge->pumpFd, channelToSocket.data(), channelToSocket.size(), kNoSignal);
            if (count > 0) channelToSocket.erase(channelToSocket.begin(), channelToSocket.begin() + count);
            else if (!isWouldBlock(lastSocketError())) break;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(2));
    }
}

static void cleanupProxy(ProxyBridge*& bridge) {
    if (bridge == nullptr) return;
    bridge->stopping.store(true);
    shutdown(bridge->pumpFd, kShutdownBoth);
    if (bridge->thread.joinable()) bridge->thread.join();
    if (bridge->channel != nullptr) {
        libssh2_channel_close(bridge->channel);
        libssh2_channel_free(bridge->channel);
    }
    if (bridge->session != nullptr) {
        libssh2_session_disconnect(bridge->session, "KaiTerm proxy disconnected");
        libssh2_session_free(bridge->session);
    }
    closeFd(bridge->targetFd);
    closeFd(bridge->pumpFd);
    closeFd(bridge->socketFd);
    delete bridge;
    bridge = nullptr;
}

static int setupProxy(
    JNIEnv* env,
    jobject hostKeyCheck,
    NativeSession* target,
    const std::string& targetHost,
    int targetPort,
    const std::string& proxyHost,
    int proxyPort,
    const std::string& proxyUser,
    const std::string& proxyPassword,
    const std::string& proxyPrivateKey,
    const std::string& proxyPassphrase,
    bool proxyAgent,
    int proxyTimeoutSeconds,
    bool proxyCompression,
    const std::vector<std::string>& optionNames,
    const std::vector<std::string>& optionValues
) {
    auto bridge = new ProxyBridge();
    bridge->session = libssh2_session_init();
    if (bridge->session == nullptr) {
        delete bridge;
        setError(target, "Failed to create proxy SSH session.");
        return -1;
    }
    long timeout = std::max(1, proxyTimeoutSeconds) * 1000L;
    libssh2_session_set_timeout(bridge->session, timeout);
    if (proxyCompression) libssh2_session_flag(bridge->session, LIBSSH2_FLAG_COMPRESS, 1);
    // The hop has its own options (timeout, address family, agent socket...): apply them to a scratch session so
    // they don't overwrite the target's.
    NativeSession hop;
    if (applyOptions(&hop, bridge->session, optionNames, optionValues) != 0) {
        target->error = hop.error;
        cleanupProxy(bridge);
        return -1;
    }
    bridge->socketFd = connectSocket(proxyHost, proxyPort, hop.addressFamily, timeout, target->error);
    if (bridge->socketFd < 0) {
        cleanupProxy(bridge);
        return -1;
    }
    libssh2_session_set_blocking(bridge->session, 0);
    int rc = runBlocking(bridge->socketFd, bridge->session, timeout, [&] {
        return libssh2_session_handshake(bridge->session, bridge->socketFd);
    });
    if (rc == 0 && hostKeyCheck != nullptr) {
        // Ask the app to verify the jump host's key before any credentials are sent to it.
        std::string fingerprint = hostKeyFingerprint(bridge->session);
        jclass checkClass = env->GetObjectClass(hostKeyCheck);
        jmethodID verify = env->GetMethodID(checkClass, "verify", "(Ljava/lang/String;)Z");
        bool trusted = false;
        if (verify != nullptr && !fingerprint.empty()) {
            jstring text = env->NewStringUTF(fingerprint.c_str());
            trusted = env->CallBooleanMethod(hostKeyCheck, verify, text) == JNI_TRUE;
            if (env->ExceptionCheck()) { env->ExceptionClear(); trusted = false; }
            env->DeleteLocalRef(text);
        }
        if (!trusted) {
            setError(target, "Proxy host key was rejected.");
            cleanupProxy(bridge);
            return -1;
        }
    }
    if (rc == 0) {
        if (proxyAgent) rc = authenticateAgent(bridge->socketFd, bridge->session, timeout, proxyUser, hop.agentPath);
        else if (!proxyPrivateKey.empty()) rc = authenticatePublicKey(bridge->socketFd, bridge->session, timeout, proxyUser, proxyPrivateKey, proxyPassphrase);
        else rc = authenticatePassword(bridge->socketFd, bridge->session, timeout, proxyUser, proxyPassword);
    }
    if (rc != 0) {
        setError(target, sessionError(bridge->session, "Proxy authentication failed."));
        cleanupProxy(bridge);
        return rc;
    }
    bridge->channel = runBlockingPointer<LIBSSH2_CHANNEL>(bridge->socketFd, bridge->session, timeout, [&] {
        return libssh2_channel_direct_tcpip_ex(bridge->session, targetHost.c_str(), targetPort, "127.0.0.1", 0);
    });
    if (bridge->channel == nullptr) {
        setError(target, sessionError(bridge->session, "Failed to open proxy jump channel."));
        cleanupProxy(bridge);
        return -1;
    }
    int pair[2];
    if (makeSocketPair(pair) != 0) {
        setError(target, "Failed to create proxy jump transport.");
        cleanupProxy(bridge);
        return -1;
    }
    bridge->targetFd = pair[0];
    bridge->pumpFd = pair[1];
    bridge->thread = std::thread(pumpProxy, bridge);
    target->proxy = bridge;
    target->socketFd = bridge->targetFd;
    return 0;
}

static std::string sanitizeEntryField(const char* value, size_t length) {
    std::string result(value == nullptr ? "" : std::string(value, length));
    for (char& character : result) {
        if (static_cast<unsigned char>(character) == 0x1f || character == '\n' || character == '\r') character = ' ';
    }
    return result;
}

static std::string joinRemotePath(const std::string& parent, const std::string& name) {
    if (parent.empty() || parent == ".") return name;
    if (parent == "/") return "/" + name;
    return parent.back() == '/' ? parent + name : parent + "/" + name;
}

extern "C" {

JNIEXPORT jlong JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_createSession(JNIEnv*, jobject) {
    ensureLibssh2Initialized();
    auto nativeSession = new NativeSession();
    nativeSession->handle = libssh2_session_init();
    if (nativeSession->handle == nullptr) {
        delete nativeSession;
        return 0;
    }
    *libssh2_session_abstract(nativeSession->handle) = nativeSession;
    libssh2_session_callback_set2(nativeSession->handle, LIBSSH2_CALLBACK_RECV, reinterpret_cast<libssh2_cb_generic*>(receiveSessionData));
    return reinterpret_cast<jlong>(nativeSession);
}

JNIEXPORT jint JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_connect(
    JNIEnv* env, jobject, jlong sessionPtr, jstring host, jint port, jstring user,
    jint timeoutSeconds, jboolean compression, jboolean, jboolean,
    jobjectArray optionNames, jobjectArray optionValues,
    jstring proxyHost, jint proxyPort, jstring proxyUser, jstring proxyPassword,
    jstring proxyPrivateKey, jstring proxyPassphrase, jboolean proxyAgentAuthentication,
    jint proxyTimeoutSeconds, jboolean proxyCompression, jboolean,
    jobjectArray proxyOptionNames, jobjectArray proxyOptionValues,
    jobject proxyHostKeyCheck
) {
    auto session = reinterpret_cast<NativeSession*>(sessionPtr);
    if (session == nullptr || session->handle == nullptr) return -1;
    session->error.clear();
    session->timeoutMillis = std::max(1, timeoutSeconds) * 1000L;
    libssh2_session_set_timeout(session->handle, session->timeoutMillis);
    if (compression == JNI_TRUE) libssh2_session_flag(session->handle, LIBSSH2_FLAG_COMPRESS, 1);

    auto names = stringArrayFromJObjectArray(env, optionNames);
    auto values = stringArrayFromJObjectArray(env, optionValues);
    if (applyOptions(session, session->handle, names, values) != 0) return -1;

    std::string nativeHost = stringFromJString(env, host);
    std::string nativeProxyHost = stringFromJString(env, proxyHost);
    if (nativeProxyHost.empty()) {
        session->socketFd = connectSocket(nativeHost, port, session->addressFamily, session->timeoutMillis, session->error);
        if (session->socketFd < 0) return -1;
    } else {
        int proxyRc = setupProxy(
            env, proxyHostKeyCheck, session, nativeHost, port,
            nativeProxyHost, proxyPort, stringFromJString(env, proxyUser),
            stringFromJString(env, proxyPassword), stringFromJString(env, proxyPrivateKey),
            stringFromJString(env, proxyPassphrase), proxyAgentAuthentication == JNI_TRUE,
            proxyTimeoutSeconds, proxyCompression == JNI_TRUE,
            stringArrayFromJObjectArray(env, proxyOptionNames),
            stringArrayFromJObjectArray(env, proxyOptionValues)
        );
        if (proxyRc != 0) return proxyRc;
    }

    libssh2_session_set_blocking(session->handle, 0);
    int rc = runBlocking(session->socketFd, session->handle, session->timeoutMillis, [&] {
        return libssh2_session_handshake(session->handle, session->socketFd);
    });
    if (rc != 0) setError(session, sessionError(session->handle, "SSH handshake failed."));
    else if (session->keepaliveInterval > 0) libssh2_keepalive_config(session->handle, 1, static_cast<unsigned>(session->keepaliveInterval));
    return rc;
}

JNIEXPORT jstring JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_getFingerprint(JNIEnv* env, jobject, jlong sessionPtr) {
    auto session = reinterpret_cast<NativeSession*>(sessionPtr);
    std::string fingerprint = session == nullptr ? "" : hostKeyFingerprint(session->handle);
    if (fingerprint.empty()) return nullptr;
    return env->NewStringUTF(fingerprint.c_str());
}

JNIEXPORT jint JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_authenticatePassword(
    JNIEnv* env, jobject, jlong sessionPtr, jstring user, jstring pass
) {
    auto session = reinterpret_cast<NativeSession*>(sessionPtr);
    int rc = authenticatePassword(session->socketFd, session->handle, session->timeoutMillis,
                                  stringFromJString(env, user), stringFromJString(env, pass));
    if (rc != 0) setError(session, sessionError(session->handle, "Password authentication failed."));
    return rc;
}

JNIEXPORT jint JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_authenticatePublicKey(
    JNIEnv* env, jobject, jlong sessionPtr, jstring user, jstring privateKey, jstring passphrase
) {
    auto session = reinterpret_cast<NativeSession*>(sessionPtr);
    int rc = authenticatePublicKey(session->socketFd, session->handle, session->timeoutMillis,
                                   stringFromJString(env, user), stringFromJString(env, privateKey),
                                   stringFromJString(env, passphrase));
    if (rc != 0) setError(session, sessionError(session->handle, "Public-key authentication failed."));
    return rc;
}

JNIEXPORT jint JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_authenticateAgent(
    JNIEnv* env, jobject, jlong sessionPtr, jstring user
) {
    auto session = reinterpret_cast<NativeSession*>(sessionPtr);
    int rc = authenticateAgent(session->socketFd, session->handle, session->timeoutMillis, stringFromJString(env, user), session->agentPath);
    if (rc != 0) setError(session, sessionError(session->handle, "SSH-agent authentication failed."));
    return rc;
}

JNIEXPORT jlong JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_openChannel(JNIEnv*, jobject, jlong sessionPtr) {
    auto session = reinterpret_cast<NativeSession*>(sessionPtr);
    std::lock_guard<std::mutex> lock(session->ioMutex);
    auto channel = new NativeChannel();
    channel->session = session;
    channel->handle = runBlockingPointer<LIBSSH2_CHANNEL>(session->socketFd, session->handle, session->timeoutMillis, [&] {
        return libssh2_channel_open_session(session->handle);
    });
    if (channel->handle == nullptr) {
        setError(session, sessionError(session->handle, "Failed to open SSH channel."));
        delete channel;
        return 0;
    }
    return reinterpret_cast<jlong>(channel);
}

JNIEXPORT jint JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_requestPty(
    JNIEnv* env, jobject, jlong channelPtr, jstring term, jint cols, jint rows
) {
    auto channel = reinterpret_cast<NativeChannel*>(channelPtr);
    std::lock_guard<std::mutex> lock(channel->session->ioMutex);
    std::string terminal = stringFromJString(env, term);
    return runBlocking(channel->session->socketFd, channel->session->handle, channel->session->timeoutMillis, [&] {
        return libssh2_channel_request_pty_ex(
            channel->handle, terminal.c_str(), terminal.size(), nullptr, 0, cols, rows, 0, 0
        );
    });
}

JNIEXPORT jint JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_shell(JNIEnv*, jobject, jlong channelPtr) {
    auto channel = reinterpret_cast<NativeChannel*>(channelPtr);
    std::lock_guard<std::mutex> lock(channel->session->ioMutex);
    return runBlocking(channel->session->socketFd, channel->session->handle, channel->session->timeoutMillis, [&] {
        return libssh2_channel_shell(channel->handle);
    });
}

JNIEXPORT jint JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_execute(
    JNIEnv* env, jobject, jlong channelPtr, jstring command
) {
    auto channel = reinterpret_cast<NativeChannel*>(channelPtr);
    std::lock_guard<std::mutex> lock(channel->session->ioMutex);
    std::string value = stringFromJString(env, command);
    return runBlocking(channel->session->socketFd, channel->session->handle, channel->session->timeoutMillis, [&] {
        return libssh2_channel_process_startup(channel->handle, "exec", 4, value.c_str(), value.size());
    });
}

JNIEXPORT jlong JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_openDirectChannel(
    JNIEnv* env, jobject, jlong sessionPtr, jstring host, jint port
) {
    auto session = reinterpret_cast<NativeSession*>(sessionPtr);
    std::lock_guard<std::mutex> lock(session->ioMutex);
    std::string target = stringFromJString(env, host);
    auto handle = runBlockingPointer<LIBSSH2_CHANNEL>(session->socketFd, session->handle, session->timeoutMillis, [&] {
        return libssh2_channel_direct_tcpip_ex(session->handle, target.c_str(), port, "127.0.0.1", 0);
    });
    if (handle == nullptr) {
        setError(session, sessionError(session->handle, "Failed to open SSH forward."));
        return 0;
    }
    return reinterpret_cast<jlong>(new NativeChannel{session, handle});
}

JNIEXPORT jlong JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_openRemoteListener(
    JNIEnv* env, jobject, jlong sessionPtr, jstring bindHost, jint bindPort
) {
    auto session = reinterpret_cast<NativeSession*>(sessionPtr);
    std::lock_guard<std::mutex> lock(session->ioMutex);
    std::string bind = stringFromJString(env, bindHost);
    int boundPort = bindPort;
    auto handle = runBlockingPointer<LIBSSH2_LISTENER>(session->socketFd, session->handle, session->timeoutMillis, [&] {
        return libssh2_channel_forward_listen_ex(session->handle, bind.c_str(), bindPort, &boundPort, 16);
    });
    if (handle == nullptr) {
        setError(session, sessionError(session->handle, "Failed to open remote SSH tunnel."));
        return 0;
    }
    return reinterpret_cast<jlong>(new NativeListener{session, handle});
}

JNIEXPORT jlong JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_acceptRemoteChannel(JNIEnv*, jobject, jlong listenerPtr) {
    auto listener = reinterpret_cast<NativeListener*>(listenerPtr);
    if (listener == nullptr) return 0;
    std::lock_guard<std::mutex> lock(listener->session->ioMutex);
    auto handle = runBlockingPointer<LIBSSH2_CHANNEL>(listener->session->socketFd, listener->session->handle, listener->session->timeoutMillis, [&] {
        return libssh2_channel_forward_accept(listener->handle);
    });
    return handle == nullptr ? 0 : reinterpret_cast<jlong>(new NativeChannel{listener->session, handle});
}

JNIEXPORT void JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_closeRemoteListener(JNIEnv*, jobject, jlong listenerPtr) {
    auto listener = reinterpret_cast<NativeListener*>(listenerPtr);
    if (listener == nullptr) return;
    std::lock_guard<std::mutex> lock(listener->session->ioMutex);
    libssh2_channel_forward_cancel(listener->handle);
    delete listener;
}

JNIEXPORT jlong JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_openSftp(JNIEnv*, jobject, jlong sessionPtr) {
    auto session = reinterpret_cast<NativeSession*>(sessionPtr);
    std::lock_guard<std::mutex> lock(session->ioMutex);
    auto nativeSftp = new NativeSftp();
    nativeSftp->session = session;
    nativeSftp->handle = runBlockingPointer<LIBSSH2_SFTP>(session->socketFd, session->handle, session->timeoutMillis, [&] {
        return libssh2_sftp_init(session->handle);
    });
    if (nativeSftp->handle == nullptr) {
        setError(session, sessionError(session->handle, "Failed to open SFTP subsystem."));
        delete nativeSftp;
        return 0;
    }
    return reinterpret_cast<jlong>(nativeSftp);
}

JNIEXPORT jobjectArray JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_listSftpDirectory(
    JNIEnv* env, jobject, jlong sftpPtr, jstring path
) {
    auto sftp = reinterpret_cast<NativeSftp*>(sftpPtr);
    std::lock_guard<std::mutex> lock(sftp->session->ioMutex);
    std::string nativePath = stringFromJString(env, path);
    if (nativePath.empty()) nativePath = ".";
    LIBSSH2_SFTP_HANDLE* directory = runBlockingPointer<LIBSSH2_SFTP_HANDLE>(
        sftp->session->socketFd, sftp->session->handle, sftp->session->timeoutMillis,
        [&] { return libssh2_sftp_opendir(sftp->handle, nativePath.c_str()); }
    );
    if (directory == nullptr) return stringVectorToJArray(env, {});

    std::vector<std::string> entries;
    char nameBuffer[4096];
    char longEntry[4096];
    LIBSSH2_SFTP_ATTRIBUTES attributes{};
    while (true) {
        int count = runBlocking(sftp->session->socketFd, sftp->session->handle, sftp->session->timeoutMillis, [&] {
            return libssh2_sftp_readdir_ex(
                directory, nameBuffer, sizeof(nameBuffer), longEntry, sizeof(longEntry), &attributes
            );
        });
        if (count <= 0) break;
        std::string name = sanitizeEntryField(nameBuffer, static_cast<size_t>(count));
        bool directoryEntry = (attributes.flags & LIBSSH2_SFTP_ATTR_PERMISSIONS) != 0 &&
            LIBSSH2_SFTP_S_ISDIR(attributes.permissions);
        std::ostringstream row;
        row << name << static_cast<char>(0x1f)
            << (directoryEntry ? "1" : "0") << static_cast<char>(0x1f)
            << joinRemotePath(nativePath, name) << static_cast<char>(0x1f)
            << (((attributes.flags & LIBSSH2_SFTP_ATTR_SIZE) != 0) ? attributes.filesize : 0) << static_cast<char>(0x1f)
            << std::oct << (((attributes.flags & LIBSSH2_SFTP_ATTR_PERMISSIONS) != 0) ? attributes.permissions : 0)
            << std::dec << static_cast<char>(0x1f)
            << (((attributes.flags & LIBSSH2_SFTP_ATTR_ACMODTIME) != 0) ? attributes.mtime : 0);
        entries.push_back(row.str());
    }
    libssh2_sftp_closedir(directory);
    return stringVectorToJArray(env, entries);
}

JNIEXPORT void JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_closeSftp(JNIEnv*, jobject, jlong sftpPtr) {
    auto sftp = reinterpret_cast<NativeSftp*>(sftpPtr);
    if (sftp == nullptr) return;
    std::lock_guard<std::mutex> lock(sftp->session->ioMutex);
    if (sftp->handle != nullptr) libssh2_sftp_shutdown(sftp->handle);
    delete sftp;
}

JNIEXPORT jlong JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_openSftpFile(
    JNIEnv* env, jobject, jlong sftpPtr, jstring path, jboolean write
) {
    auto sftp = reinterpret_cast<NativeSftp*>(sftpPtr);
    std::lock_guard<std::mutex> lock(sftp->session->ioMutex);
    std::string nativePath = stringFromJString(env, path);
    unsigned long flags = write == JNI_TRUE
        ? (LIBSSH2_FXF_WRITE | LIBSSH2_FXF_CREAT | LIBSSH2_FXF_TRUNC)
        : LIBSSH2_FXF_READ;
    long mode = write == JNI_TRUE ? 0644 : 0;
    LIBSSH2_SFTP_HANDLE* handle = runBlockingPointer<LIBSSH2_SFTP_HANDLE>(
        sftp->session->socketFd, sftp->session->handle, sftp->session->timeoutMillis,
        [&] {
            return libssh2_sftp_open_ex(
                sftp->handle, nativePath.c_str(), static_cast<unsigned int>(nativePath.size()),
                flags, mode, LIBSSH2_SFTP_OPENFILE
            );
        }
    );
    if (handle == nullptr) {
        setError(sftp->session, sftpErrorMessage(sftp, write == JNI_TRUE ? "Could not create the remote file." : "Could not open the remote file."));
        return 0;
    }
    auto file = new NativeSftpFile();
    file->sftp = sftp;
    file->handle = handle;
    return reinterpret_cast<jlong>(file);
}

JNIEXPORT jint JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_readSftpFile(
    JNIEnv* env, jobject, jlong filePtr, jbyteArray buffer
) {
    auto file = reinterpret_cast<NativeSftpFile*>(filePtr);
    jsize length = env->GetArrayLength(buffer);
    std::vector<char> bytes(static_cast<size_t>(length));
    std::lock_guard<std::mutex> lock(file->sftp->session->ioMutex);
    ssize_t count = runBlocking(file->sftp->session->socketFd, file->sftp->session->handle, file->sftp->session->timeoutMillis, [&] {
        return static_cast<int>(libssh2_sftp_read(file->handle, bytes.data(), bytes.size()));
    });
    if (count > 0) env->SetByteArrayRegion(buffer, 0, static_cast<jsize>(count), reinterpret_cast<jbyte*>(bytes.data()));
    if (count < 0) setError(file->sftp->session, sftpErrorMessage(file->sftp, "Could not read the remote file."));
    return static_cast<jint>(count);
}

JNIEXPORT jint JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_writeSftpFile(
    JNIEnv* env, jobject, jlong filePtr, jbyteArray buffer, jint length
) {
    auto file = reinterpret_cast<NativeSftpFile*>(filePtr);
    jbyte* bytes = env->GetByteArrayElements(buffer, nullptr);
    std::lock_guard<std::mutex> lock(file->sftp->session->ioMutex);
    // libssh2_sftp_write routinely returns fewer bytes than requested; the
    // caller must resend the remainder, so this loop is required, not defensive.
    jint written = 0;
    while (written < length) {
        ssize_t count = runBlocking(file->sftp->session->socketFd, file->sftp->session->handle, file->sftp->session->timeoutMillis, [&] {
            return static_cast<int>(libssh2_sftp_write(
                file->handle, reinterpret_cast<char*>(bytes) + written, static_cast<size_t>(length - written)
            ));
        });
        if (count < 0) {
            setError(file->sftp->session, sftpErrorMessage(file->sftp, "Could not write the remote file."));
            env->ReleaseByteArrayElements(buffer, bytes, JNI_ABORT);
            return static_cast<jint>(count);
        }
        written += static_cast<jint>(count);
    }
    env->ReleaseByteArrayElements(buffer, bytes, JNI_ABORT);
    return written;
}

JNIEXPORT void JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_closeSftpFile(JNIEnv*, jobject, jlong filePtr) {
    auto file = reinterpret_cast<NativeSftpFile*>(filePtr);
    if (file == nullptr) return;
    std::lock_guard<std::mutex> lock(file->sftp->session->ioMutex);
    if (file->handle != nullptr) libssh2_sftp_close_handle(file->handle);
    delete file;
}

JNIEXPORT jint JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_makeSftpDirectory(
    JNIEnv* env, jobject, jlong sftpPtr, jstring path
) {
    auto sftp = reinterpret_cast<NativeSftp*>(sftpPtr);
    std::lock_guard<std::mutex> lock(sftp->session->ioMutex);
    std::string nativePath = stringFromJString(env, path);
    int rc = runBlocking(sftp->session->socketFd, sftp->session->handle, sftp->session->timeoutMillis, [&] {
        return libssh2_sftp_mkdir_ex(sftp->handle, nativePath.c_str(), static_cast<unsigned int>(nativePath.size()), 0755);
    });
    if (rc != 0) setError(sftp->session, sftpErrorMessage(sftp, "Could not create the folder."));
    return rc;
}

JNIEXPORT jint JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_removeSftpDirectory(
    JNIEnv* env, jobject, jlong sftpPtr, jstring path
) {
    auto sftp = reinterpret_cast<NativeSftp*>(sftpPtr);
    std::lock_guard<std::mutex> lock(sftp->session->ioMutex);
    std::string nativePath = stringFromJString(env, path);
    int rc = runBlocking(sftp->session->socketFd, sftp->session->handle, sftp->session->timeoutMillis, [&] {
        return libssh2_sftp_rmdir_ex(sftp->handle, nativePath.c_str(), static_cast<unsigned int>(nativePath.size()));
    });
    if (rc != 0) setError(sftp->session, sftpErrorMessage(sftp, "Could not delete the folder."));
    return rc;
}

JNIEXPORT jint JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_removeSftpFile(
    JNIEnv* env, jobject, jlong sftpPtr, jstring path
) {
    auto sftp = reinterpret_cast<NativeSftp*>(sftpPtr);
    std::lock_guard<std::mutex> lock(sftp->session->ioMutex);
    std::string nativePath = stringFromJString(env, path);
    int rc = runBlocking(sftp->session->socketFd, sftp->session->handle, sftp->session->timeoutMillis, [&] {
        return libssh2_sftp_unlink_ex(sftp->handle, nativePath.c_str(), static_cast<unsigned int>(nativePath.size()));
    });
    if (rc != 0) setError(sftp->session, sftpErrorMessage(sftp, "Could not delete the file."));
    return rc;
}

JNIEXPORT jint JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_renameSftp(
    JNIEnv* env, jobject, jlong sftpPtr, jstring from, jstring to
) {
    auto sftp = reinterpret_cast<NativeSftp*>(sftpPtr);
    std::lock_guard<std::mutex> lock(sftp->session->ioMutex);
    std::string source = stringFromJString(env, from);
    std::string target = stringFromJString(env, to);
    int rc = runBlocking(sftp->session->socketFd, sftp->session->handle, sftp->session->timeoutMillis, [&] {
        return libssh2_sftp_rename_ex(
            sftp->handle, source.c_str(), static_cast<unsigned int>(source.size()), target.c_str(), static_cast<unsigned int>(target.size()),
            LIBSSH2_SFTP_RENAME_OVERWRITE | LIBSSH2_SFTP_RENAME_ATOMIC | LIBSSH2_SFTP_RENAME_NATIVE
        );
    });
    if (rc != 0) setError(sftp->session, sftpErrorMessage(sftp, "Could not rename the item."));
    return rc;
}

JNIEXPORT jint JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_chmodSftp(
    JNIEnv* env, jobject, jlong sftpPtr, jstring path, jint mode
) {
    auto sftp = reinterpret_cast<NativeSftp*>(sftpPtr);
    std::lock_guard<std::mutex> lock(sftp->session->ioMutex);
    std::string nativePath = stringFromJString(env, path);
    LIBSSH2_SFTP_ATTRIBUTES attributes;
    std::memset(&attributes, 0, sizeof(attributes));
    attributes.flags = LIBSSH2_SFTP_ATTR_PERMISSIONS;
    attributes.permissions = static_cast<unsigned long>(mode) & 07777UL;
    int rc = runBlocking(sftp->session->socketFd, sftp->session->handle, sftp->session->timeoutMillis, [&] {
        return libssh2_sftp_stat_ex(sftp->handle, nativePath.c_str(), static_cast<unsigned int>(nativePath.size()), LIBSSH2_SFTP_SETSTAT, &attributes);
    });
    if (rc != 0) setError(sftp->session, sftpErrorMessage(sftp, "Could not change the permissions."));
    return rc;
}

JNIEXPORT jstring JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_realpathSftp(
    JNIEnv* env, jobject, jlong sftpPtr, jstring path
) {
    auto sftp = reinterpret_cast<NativeSftp*>(sftpPtr);
    std::lock_guard<std::mutex> lock(sftp->session->ioMutex);
    std::string nativePath = stringFromJString(env, path);
    char resolved[4096];
    int length = runBlocking(sftp->session->socketFd, sftp->session->handle, sftp->session->timeoutMillis, [&] {
        return libssh2_sftp_symlink_ex(
            sftp->handle, nativePath.c_str(), static_cast<unsigned int>(nativePath.size()), resolved, sizeof(resolved), LIBSSH2_SFTP_REALPATH
        );
    });
    if (length < 0) {
        setError(sftp->session, sftpErrorMessage(sftp, "Could not resolve the path."));
        return nullptr;
    }
    return env->NewStringUTF(std::string(resolved, static_cast<size_t>(length)).c_str());
}

JNIEXPORT jstring JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_sftpError(JNIEnv* env, jobject, jlong sftpPtr) {
    auto sftp = reinterpret_cast<NativeSftp*>(sftpPtr);
    std::string message = sftp == nullptr ? "SFTP operation failed." : sftp->session->error;
    if (message.empty()) message = sftpErrorMessage(sftp, "SFTP operation failed.");
    return env->NewStringUTF(message.c_str());
}

JNIEXPORT jint JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_readChannel(
    JNIEnv* env, jobject, jlong channelPtr, jbyteArray buffer
) {
    jsize length = env->GetArrayLength(buffer);
    std::vector<char> bytes(static_cast<size_t>(length));
    auto channel = reinterpret_cast<NativeChannel*>(channelPtr);
    std::lock_guard<std::mutex> lock(channel->session->ioMutex);
    const int keepaliveInterval = channel->session->keepaliveInterval;
    if (keepaliveInterval > 0) {
        auto now = std::chrono::steady_clock::now();
        if (now - channel->session->lastChannelRead >= std::chrono::seconds(keepaliveInterval)) {
            channel->session->lastReceived = now;
        }
        channel->session->lastChannelRead = now;
        int nextKeepalive = 0;
        int keepalive = libssh2_keepalive_send(channel->session->handle, &nextKeepalive);
        if (keepalive != 0 && keepalive != LIBSSH2_ERROR_EAGAIN) {
            LOGE("SSH keepalive send failed session=%p rc=%d", static_cast<void*>(channel->session), keepalive);
            return -1;
        }
    }
    ssize_t count = libssh2_channel_read(channel->handle, bytes.data(), bytes.size());
    if (count > 0) env->SetByteArrayRegion(buffer, 0, static_cast<jsize>(count), reinterpret_cast<jbyte*>(bytes.data()));
    if (keepaliveInterval > 0 && (count == 0 || count == LIBSSH2_ERROR_EAGAIN) &&
        std::chrono::steady_clock::now() - channel->session->lastReceived >=
            std::chrono::seconds(static_cast<long>(keepaliveInterval) * channel->session->keepaliveCountMax)) {
        setError(channel->session, "SSH server did not respond to " + std::to_string(channel->session->keepaliveCountMax) + " keepalives.");
        LOGE("SSH keepalive timeout session=%p interval=%d count=%d", static_cast<void*>(channel->session), keepaliveInterval, channel->session->keepaliveCountMax);
        return -1;
    }
    if (count == LIBSSH2_ERROR_EAGAIN) return 0;
    if (count == 0 && libssh2_channel_eof(channel->handle) != 0) return -1;
    return static_cast<jint>(count);
}

JNIEXPORT jint JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_writeChannel(
    JNIEnv* env, jobject, jlong channelPtr, jbyteArray buffer
) {
    jsize length = env->GetArrayLength(buffer);
    jbyte* bytes = env->GetByteArrayElements(buffer, nullptr);
    auto channel = reinterpret_cast<NativeChannel*>(channelPtr);
    std::lock_guard<std::mutex> lock(channel->session->ioMutex);
    ssize_t count = runBlocking(channel->session->socketFd, channel->session->handle, channel->session->timeoutMillis, [&] {
        return static_cast<int>(libssh2_channel_write(channel->handle,
            reinterpret_cast<char*>(bytes), static_cast<size_t>(length)));
    });
    env->ReleaseByteArrayElements(buffer, bytes, JNI_ABORT);
    return static_cast<jint>(count);
}

JNIEXPORT jint JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_resizePty(
    JNIEnv*, jobject, jlong channelPtr, jint cols, jint rows
) {
    auto channel = reinterpret_cast<NativeChannel*>(channelPtr);
    std::lock_guard<std::mutex> lock(channel->session->ioMutex);
    return runBlocking(channel->session->socketFd, channel->session->handle, channel->session->timeoutMillis, [&] {
        return libssh2_channel_request_pty_size(channel->handle, cols, rows);
    });
}

JNIEXPORT void JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_closeChannel(JNIEnv*, jobject, jlong channelPtr) {
    auto channel = reinterpret_cast<NativeChannel*>(channelPtr);
    if (channel == nullptr) return;
    std::lock_guard<std::mutex> lock(channel->session->ioMutex);
    libssh2_channel_send_eof(channel->handle);
    libssh2_channel_close(channel->handle);
    libssh2_channel_free(channel->handle);
    delete channel;
}

JNIEXPORT void JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_freeSession(JNIEnv*, jobject, jlong sessionPtr) {
    auto session = reinterpret_cast<NativeSession*>(sessionPtr);
    if (session == nullptr) return;
    if (session->proxy != nullptr) {
        cleanupProxy(session->proxy);
        session->socketFd = -1;
    }
    if (session->handle != nullptr) {
        libssh2_session_disconnect(session->handle, "KaiTerm disconnected");
        libssh2_session_free(session->handle);
    }
    closeFd(session->socketFd);
    delete session;
}

JNIEXPORT jstring JNICALL
Java_dev_kaiterm_shared_ssh_NativeSshClient_getError(JNIEnv* env, jobject, jlong sessionPtr) {
    auto session = reinterpret_cast<NativeSession*>(sessionPtr);
    std::string error = session == nullptr ? "SSH connection failed." : session->error;
    if (error.empty() && session != nullptr) error = sessionError(session->handle, "SSH connection failed.");
    return env->NewStringUTF(error.c_str());
}

}
