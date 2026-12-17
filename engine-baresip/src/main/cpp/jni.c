#include "bridge.h"
#include "android_video.h"

#include <android/native_window_jni.h>
#include <errno.h>
#include <jni.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <unistd.h>

enum { MAX_OPTIONS = 48, MAX_QUEUE = 256, TS_MAX_INPUT = 4096 };

struct ts_bridge {
    JavaVM *vm;
    JNIEnv *env; // Set and used only by the engine thread.
    jobject owner;
    jmethodID on_event;
    jmethodID string_ctor;
    jmethodID get_bytes;
    jclass string_type;
    jstring charset;
    int wake_fd;
    char *dir;
    char **options;
    struct ts_command *head;
    struct ts_command *tail;
    unsigned pending;
    bool stopping;
    uint64_t generation;
};

// libbaresip has a single process-wide UA group. This lock protects publication
// and the short message queue only. Never call Java or the engine while locked.
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static struct ts_bridge *active;
static uint64_t generation;

static void forget(char *s)
{
    if (!s) return;
    volatile unsigned char *p = (volatile unsigned char *)s;
    size_t length = strlen(s);
    while (length--) *p++ = 0;
    free(s);
}

void ts_clear_options(char **options)
{
    if (!options) return;
    for (size_t i = 0; options[i]; ++i) {
        forget(options[i]);
        options[i] = NULL;
    }
}

void ts_commands_free(struct ts_command *head)
{
    while (head) {
        struct ts_command *next = head->next;
        forget(head->value);
        free(head);
        head = next;
    }
}

// JNI's modified UTF-8 is not SIP UTF-8. Convert via the platform codec in
// both directions, including malformed or non-BMP text sent by a peer.
static char *copy_string(JNIEnv *env, jmethodID get_bytes, jstring charset,
                         jstring input, size_t max_length)
{
    if (!input || (*env)->GetStringLength(env, input) > (jsize)max_length)
        return NULL;
    jbyteArray bytes = (*env)->CallObjectMethod(env, input, get_bytes, charset);
    if (!bytes || (*env)->ExceptionCheck(env)) return NULL;
    size_t len = (size_t)(*env)->GetArrayLength(env, bytes);
    char *result = len <= max_length ? calloc(len + 1, 1) : NULL;
    if (result) {
        (*env)->GetByteArrayRegion(env, bytes, 0, (jsize)len, (jbyte *)result);
        if ((*env)->ExceptionCheck(env) || memchr(result, '\0', len)) {
            forget(result);
            result = NULL;
        }
    }
    (*env)->DeleteLocalRef(env, bytes);
    return result;
}

static jstring as_java(struct ts_bridge *b, const char *s)
{
    JNIEnv *env = b->env;
    jsize n = s ? (jsize)strlen(s) : 0;
    jbyteArray bytes = (*env)->NewByteArray(env, n);
    if (!bytes) return NULL;
    if (n) (*env)->SetByteArrayRegion(env, bytes, 0, n, (const jbyte *)s);
    if ((*env)->ExceptionCheck(env)) return NULL;
    return (*env)->NewObject(env, b->string_type, b->string_ctor, bytes, b->charset);
}

void ts_emit(struct ts_bridge *b, const char *name, const char *id,
             int code, const char *value)
{
    JNIEnv *env = b->env;
    if ((*env)->PushLocalFrame(env, 8) == JNI_OK) {
        jstring jname = (*env)->NewStringUTF(env, name);
        jstring jid = jname ? (*env)->NewStringUTF(env, id ? id : "") : NULL;
        jstring jvalue = jid ? as_java(b, value) : NULL;
        if (jvalue) {
            (*env)->CallVoidMethod(env, b->owner, b->on_event,
                                   jname, jid, (jint)code, jvalue);
        }
        (*env)->PopLocalFrame(env, NULL);
    }
    // Never leave a pending exception on a long-lived native thread or print
    // it to logcat (the message could contain a dialled number or credential).
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
}

struct ts_command *ts_take_commands(struct ts_bridge *b)
{
    uint64_t count;
    while (read(b->wake_fd, &count, sizeof(count)) < 0 && errno == EINTR) {}
    pthread_mutex_lock(&lock);
    struct ts_command *commands = b->head;
    b->head = b->tail = NULL;
    b->pending = 0;
    pthread_mutex_unlock(&lock);
    return commands;
}

static void release(JNIEnv *env, struct ts_bridge *b)
{
    if (b->wake_fd >= 0) close(b->wake_fd);
    ts_commands_free(b->head);
    ts_clear_options(b->options);
    free(b->options);
    free(b->dir);
    if (env) {
        (*env)->DeleteGlobalRef(env, b->charset);
        (*env)->DeleteGlobalRef(env, b->string_type);
        (*env)->DeleteGlobalRef(env, b->owner);
    }
    free(b);
}

static void *worker(void *arg)
{
    struct ts_bridge *b = arg;
    JavaVM *vm = b->vm;
    JNIEnv *env = NULL;
#ifdef __ANDROID__
    int rc = (*vm)->AttachCurrentThread(vm, &env, NULL);
#else
    int rc = (*vm)->AttachCurrentThread(vm, (void **)&env, NULL);
#endif
    bool attached = rc == JNI_OK;
    if (attached) {
        b->env = env;
        ts_surface_store_clear();
        rc = ts_run(b, b->wake_fd, b->dir, b->options);
        if (rc) ts_emit(b, "error", NULL, -rc, "start");
    }
    pthread_mutex_lock(&lock);
    active = NULL;
    pthread_mutex_unlock(&lock);
    if (attached) ts_emit(b, "stopped", NULL, rc ? -rc : 0, NULL);
    release(env, b);
    if (attached) (*vm)->DetachCurrentThread(vm);
    return NULL;
}

static int prepare(JNIEnv *env, jobject owner, jstring dir, jobjectArray settings,
                   struct ts_bridge *b)
{
    if (!settings || !dir) return EINVAL;
    jsize count = (*env)->GetArrayLength(env, settings);
    if (count <= 0 || count > MAX_OPTIONS) return EINVAL;
    if ((*env)->GetJavaVM(env, &b->vm) != JNI_OK) return ENODEV;
    jclass owner_type = (*env)->GetObjectClass(env, owner);
    if (!owner_type) return ENOMEM;
    b->on_event = (*env)->GetMethodID(env, owner_type, "onEvent",
        "(Ljava/lang/String;Ljava/lang/String;ILjava/lang/String;)V");
    if (!b->on_event) return EINVAL;
    jclass str = (*env)->FindClass(env, "java/lang/String");
    if (!str) return ENOMEM;
    b->string_ctor = (*env)->GetMethodID(env, str, "<init>", "([BLjava/lang/String;)V");
    if (!b->string_ctor) return EINVAL;
    b->get_bytes = (*env)->GetMethodID(env, str, "getBytes", "(Ljava/lang/String;)[B");
    if (!b->get_bytes) return EINVAL;
    jstring charset = (*env)->NewStringUTF(env, "UTF-8");
    if (!charset) return ENOMEM;
    b->owner = (*env)->NewGlobalRef(env, owner);
    if (!b->owner) return ENOMEM;
    b->charset = (*env)->NewGlobalRef(env, charset);
    if (!b->charset) return ENOMEM;
    b->string_type = (*env)->NewGlobalRef(env, str);
    if (!b->string_type) return ENOMEM;
    b->dir = copy_string(env, b->get_bytes, charset, dir, TS_MAX_INPUT);
    if (!b->dir) return EINVAL;
    b->options = calloc((size_t)count + 1, sizeof(char *));
    if (!b->options) return ENOMEM;
    for (jsize i = 0; i < count; ++i) {
        jstring line = (*env)->GetObjectArrayElement(env, settings, i);
        if (!line) return EINVAL;
        b->options[i] = copy_string(env, b->get_bytes, charset, line, TS_MAX_INPUT);
        (*env)->DeleteLocalRef(env, line);
        if (!b->options[i] || !strchr(b->options[i], '=')) return EINVAL;
    }
    b->wake_fd = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    return b->wake_fd < 0 ? errno : 0;
}

JNIEXPORT jint JNICALL Java_io_github_xrh0905_telesip_engine_NativeSip_start(
    JNIEnv *env, jobject owner, jstring dir, jobjectArray options)
{
    struct ts_bridge *b = calloc(1, sizeof(*b));
    if (!b) return ENOMEM;
    b->wake_fd = -1;
    int err = prepare(env, owner, dir, options, b);
    if (!err) {
        pthread_mutex_lock(&lock);
        if (active) err = EALREADY;
        else {
            pthread_t thread;
            b->generation = ++generation;
            active = b;
            err = pthread_create(&thread, NULL, worker, b);
            if (err) active = NULL;
            else pthread_detach(thread);
        }
        pthread_mutex_unlock(&lock);
    }
    if (err) release(env, b);
    return err;
}

JNIEXPORT jint JNICALL Java_io_github_xrh0905_telesip_engine_NativeSip_nativeSetSurface(
    JNIEnv *env, jobject owner, jstring jid, jint kind, jobject surface)
{
    (void)owner;
    if (!jid || kind < TS_SURFACE_DISPLAY || kind > TS_SURFACE_PREVIEW)
        return EINVAL;
    jsize length = (*env)->GetStringUTFLength(env, jid);
    if (length <= 0 || length >= TS_ID_SIZE) return EINVAL;
    char id[TS_ID_SIZE];
    (*env)->GetStringUTFRegion(env, jid, 0, (*env)->GetStringLength(env, jid), id);
    ANativeWindow *window = NULL;
    if (surface) {
        window = ANativeWindow_fromSurface(env, surface);
        if (!window) return ENOMEM;
    }
    // Takes ownership of the reference; a NULL window records an explicit
    // surface removal. The following "surface" command applies it on the
    // engine thread.
    ts_surface_store_put(id, kind, window);
    return 0;
}

JNIEXPORT jint JNICALL Java_io_github_xrh0905_telesip_engine_NativeSip_command(
    JNIEnv *env, jobject owner, jstring action, jstring id, jstring value)
{
    if (!action || !id || !value) return EINVAL;
    jsize length = (*env)->GetStringUTFLength(env, action);
    jsize id_length = (*env)->GetStringUTFLength(env, id);
    if (length <= 0 || length >= TS_CMD_SIZE || id_length >= TS_ID_SIZE)
        return EINVAL;

    struct ts_command *cmd = calloc(1, sizeof(*cmd));
    if (!cmd) return ENOMEM;
    (*env)->GetStringUTFRegion(env, action, 0, (*env)->GetStringLength(env, action), cmd->name);
    (*env)->GetStringUTFRegion(env, id, 0, (*env)->GetStringLength(env, id), cmd->id);

    pthread_mutex_lock(&lock);
    struct ts_bridge *b = active;
    bool owner_ok = b && (*env)->IsSameObject(env, owner, b->owner);
    uint64_t token = owner_ok ? b->generation : 0;
    jmethodID get_bytes = owner_ok ? b->get_bytes : NULL;
    jstring charset = owner_ok ? (*env)->NewLocalRef(env, b->charset) : NULL;
    pthread_mutex_unlock(&lock);
    if (!charset) {
        free(cmd);
        return ENODEV;
    }
    cmd->value = copy_string(env, get_bytes, charset, value, TS_MAX_INPUT);
    if (!cmd->value) {
        free(cmd);
        return EINVAL;
    }

    bool stop = strcmp(cmd->name, "stop") == 0;
    int error = 0;
    pthread_mutex_lock(&lock);
    b = active;
    if (!b || b->generation != token || b->stopping) error = ESHUTDOWN;
    else if (b->pending >= MAX_QUEUE && !stop) error = EAGAIN;
    else {
        uint64_t wake = 1;
        ssize_t n;
        do {
            n = write(b->wake_fd, &wake, sizeof(wake));
        } while (n < 0 && errno == EINTR);
        if (n < 0 && errno != EAGAIN) error = errno;
        else {
            if (b->tail) b->tail->next = cmd;
            else b->head = cmd;
            b->tail = cmd;
            b->pending++;
            if (stop) b->stopping = true;
        }
    }
    pthread_mutex_unlock(&lock);
    if (error) ts_commands_free(cmd);
    return error;
}
