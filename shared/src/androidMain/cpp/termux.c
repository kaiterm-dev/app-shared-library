/*
 * PTY JNI bridge from termux/termux-app v0.118.3, terminal-emulator.
 * Upstream: https://github.com/termux/termux-app/blob/v0.118.3/terminal-emulator/src/main/jni/termux.c
 * Licensed under GPL-3.0 by the Termux project. Modified for KaiTerm.
 */
#include <dirent.h>
#include <fcntl.h>
#include <jni.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

#define TERMUX_UNUSED(x) x __attribute__((__unused__))

static int throw_runtime_exception(JNIEnv *env, const char *message) {
    jclass exception_class = (*env)->FindClass(env, "java/lang/RuntimeException");
    (*env)->ThrowNew(env, exception_class, message);
    return -1;
}

static int create_subprocess(JNIEnv *env, const char *cmd, const char *cwd,
                             char *const argv[], char **envp, int *process_id,
                             jint rows, jint columns, jint cell_width, jint cell_height) {
    int ptm = open("/dev/ptmx", O_RDWR | O_CLOEXEC);
    if (ptm < 0) return throw_runtime_exception(env, "Cannot open /dev/ptmx");

    char device_name[64];
    if (grantpt(ptm) || unlockpt(ptm) || ptsname_r(ptm, device_name, sizeof(device_name))) {
        close(ptm);
        return throw_runtime_exception(env, "Cannot initialize /dev/ptmx");
    }

    struct termios terminal_attributes;
    tcgetattr(ptm, &terminal_attributes);
    terminal_attributes.c_iflag |= IUTF8;
    terminal_attributes.c_iflag &= ~(IXON | IXOFF);
    tcsetattr(ptm, TCSANOW, &terminal_attributes);

    struct winsize size = {
        .ws_row = (unsigned short) rows,
        .ws_col = (unsigned short) columns,
        .ws_xpixel = (unsigned short) (columns * cell_width),
        .ws_ypixel = (unsigned short) (rows * cell_height)
    };
    ioctl(ptm, TIOCSWINSZ, &size);

    pid_t pid = fork();
    if (pid < 0) {
        close(ptm);
        return throw_runtime_exception(env, "Fork failed");
    }
    if (pid > 0) {
        *process_id = (int) pid;
        return ptm;
    }

    sigset_t signals_to_unblock;
    sigfillset(&signals_to_unblock);
    sigprocmask(SIG_UNBLOCK, &signals_to_unblock, NULL);
    close(ptm);
    setsid();

    int pts = open(device_name, O_RDWR);
    if (pts < 0) _exit(1);
    dup2(pts, STDIN_FILENO);
    dup2(pts, STDOUT_FILENO);
    dup2(pts, STDERR_FILENO);

    DIR *self_dir = opendir("/proc/self/fd");
    if (self_dir) {
        int self_dir_fd = dirfd(self_dir);
        struct dirent *entry;
        while ((entry = readdir(self_dir))) {
            int fd = atoi(entry->d_name);
            if (fd > STDERR_FILENO && fd != self_dir_fd) close(fd);
        }
        closedir(self_dir);
    }

    clearenv();
    if (envp) for (char **item = envp; *item; ++item) putenv(*item);
    if (chdir(cwd) != 0) perror("chdir");
    execvp(cmd, argv);
    perror("execvp");
    _exit(1);
}

static char **copy_string_array(JNIEnv *env, jobjectArray input) {
    jsize size = input ? (*env)->GetArrayLength(env, input) : 0;
    if (size == 0) return NULL;
    char **output = calloc((size_t) size + 1, sizeof(char *));
    if (!output) return NULL;
    for (jsize index = 0; index < size; ++index) {
        jstring value = (jstring) (*env)->GetObjectArrayElement(env, input, index);
        const char *utf8 = (*env)->GetStringUTFChars(env, value, NULL);
        if (!utf8) return output;
        output[index] = strdup(utf8);
        (*env)->ReleaseStringUTFChars(env, value, utf8);
        (*env)->DeleteLocalRef(env, value);
    }
    return output;
}

static void free_string_array(char **array) {
    if (!array) return;
    for (char **item = array; *item; ++item) free(*item);
    free(array);
}

JNIEXPORT jint JNICALL Java_com_termux_terminal_JNI_createSubprocess(
    JNIEnv *env, jclass TERMUX_UNUSED(clazz), jstring cmd, jstring cwd,
    jobjectArray args, jobjectArray env_vars, jintArray process_id_array,
    jint rows, jint columns, jint cell_width, jint cell_height) {
    char **argv = copy_string_array(env, args);
    char **envp = copy_string_array(env, env_vars);
    const char *cmd_utf8 = (*env)->GetStringUTFChars(env, cmd, NULL);
    const char *cwd_utf8 = (*env)->GetStringUTFChars(env, cwd, NULL);
    int process_id = 0;
    int ptm = create_subprocess(env, cmd_utf8, cwd_utf8, argv, envp, &process_id,
                                rows, columns, cell_width, cell_height);
    (*env)->ReleaseStringUTFChars(env, cmd, cmd_utf8);
    (*env)->ReleaseStringUTFChars(env, cwd, cwd_utf8);
    free_string_array(argv);
    free_string_array(envp);

    jint *result = (*env)->GetPrimitiveArrayCritical(env, process_id_array, NULL);
    if (!result) return throw_runtime_exception(env, "Cannot return process id");
    *result = process_id;
    (*env)->ReleasePrimitiveArrayCritical(env, process_id_array, result, 0);
    return ptm;
}

JNIEXPORT void JNICALL Java_com_termux_terminal_JNI_setPtyWindowSize(
    JNIEnv *TERMUX_UNUSED(env), jclass TERMUX_UNUSED(clazz), jint fd,
    jint rows, jint columns, jint cell_width, jint cell_height) {
    struct winsize size = {
        .ws_row = (unsigned short) rows,
        .ws_col = (unsigned short) columns,
        .ws_xpixel = (unsigned short) (columns * cell_width),
        .ws_ypixel = (unsigned short) (rows * cell_height)
    };
    ioctl(fd, TIOCSWINSZ, &size);
}

JNIEXPORT void JNICALL Java_com_termux_terminal_JNI_setPtyUTF8Mode(
    JNIEnv *TERMUX_UNUSED(env), jclass TERMUX_UNUSED(clazz), jint fd) {
    struct termios attributes;
    tcgetattr(fd, &attributes);
    attributes.c_iflag |= IUTF8;
    tcsetattr(fd, TCSANOW, &attributes);
}

JNIEXPORT jint JNICALL Java_com_termux_terminal_JNI_waitFor(
    JNIEnv *TERMUX_UNUSED(env), jclass TERMUX_UNUSED(clazz), jint pid) {
    int status;
    waitpid(pid, &status, 0);
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return -WTERMSIG(status);
    return 0;
}

JNIEXPORT void JNICALL Java_com_termux_terminal_JNI_close(
    JNIEnv *TERMUX_UNUSED(env), jclass TERMUX_UNUSED(clazz), jint fd) {
    close(fd);
}
