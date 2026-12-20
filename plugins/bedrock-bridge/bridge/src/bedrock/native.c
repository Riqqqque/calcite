#ifdef _WIN32
# ifndef _WIN32_WINNT
#  define _WIN32_WINNT 0x0A00
# endif
# define _CRT_SECURE_NO_WARNINGS
#endif

/* Calcite 1.1 trusted native plugin. The JVM runs on a single dedicated
 * thread. No Calcite callback context or host table is used by that thread.
 */
#ifndef _WIN32
# define _POSIX_C_SOURCE 200809L
#endif
#include <calcite_v1.h>
#include <jni.h>
#include <stddef.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#ifdef _WIN32
# define WIN32_LEAN_AND_MEAN
# include <windows.h>
# include <process.h>
# include <wchar.h>
# define SEP ";"
#else
# include <dlfcn.h>
# include <pthread.h>
# include <sys/stat.h>
# include <time.h>
# define SEP ":"
#endif

#if __has_include(<bedrock_bundle.h>)
# include <bedrock_bundle.h>
#endif
#define BRIDGE_JAR "plugins/bedrock/bridge.jar"
#define GEYSER_JAR "plugins/bedrock/geyser.jar"
#define IDENTITY_JAR "plugins/bedrock_identity/identity.jar"
#define HOME_ENV "CALCITE_BEDROCK_JAVA_HOME"
#define STOP_WAIT_MS 3500

static const CalciteHostV1 *api;
static bool launched, stopping, finished;
static bool threw(JNIEnv *env);

/* Read one immutable snapshot in the load callback. The background JVM
 * thread must never retain a host context or call the Calcite API. */
static char configured_home[4096];
static char heap_option[32] = "-Xmx384m";
static uint8_t listener_settings[512];
static size_t listener_size;
#ifdef BEDROCK_BUNDLE
static bool download_geyser;
#endif

static const char defaults[] =
    "# Bedrock Bridge. Stop Calcite before editing, then start it again.\n"
    "# local accepts this computer only. lan accepts signed-in players on your private LAN.\n"
    "# Use a whitelist on shared networks. Keep Java online mode and secure profiles enabled.\n"
    "access = \"local\"\n"
    "# auto chooses a single active private IPv4 address. With multiple interfaces, specify one.\n"
    "bind = \"auto\"\n"
    "# The port Bedrock players enter. Pick a different port from the Java listener.\n"
    "port = 19132\n\n"
    "# Shown in the Bedrock server list. Each line can use up to 128 UTF-8 bytes.\n"
    "title = \"Calcite\"\n"
    "subtitle = \"Bedrock Bridge\"\n\n"
    "# Leave empty to use JAVA_HOME. Otherwise enter the absolute path to 64-bit JDK 21.\n"
    "# Use single quotes around Windows paths, or use forward slashes.\n"
    "java_home = \"\"\n"
    "# Java heap ceiling in MiB, 192 through 2048. Native and network buffers are separate.\n"
    "heap_mib = 384\n\n"
    "# Store packages can fetch the pinned preview from download.geysermc.org on first use.\n"
    "# To install offline, put that exact JAR in plugins/bedrock/geyser.jar and set this false.\n"
    "download_geyser = true\n";

int32_t bridge_read_config(uint64_t ctx, uint8_t *out, size_t cap) {
    if (!api || api->fn_count <= 89 ||
        api->struct_size < offsetof(CalciteHostV1, config_write_default) + sizeof(api->config_write_default) ||
        !api->config_write_default || !api->config_read) return CALCITE_V1_STATUS_BAD_LAYOUT;
    int32_t rc = api->config_write_default(api->host, ctx, (const uint8_t *)defaults, sizeof(defaults) - 1);
    if (rc != CALCITE_V1_STATUS_OK) return rc < 0 ? rc : CALCITE_V1_STATUS_BAD_ARGUMENT;
    return api->config_read(api->host, ctx, out, cap);
}

int32_t bridge_settings(const uint8_t *home, size_t h, const uint8_t *options, size_t n, int32_t heap, int32_t fetch) {
    if (fetch != 0 && fetch != 1) return -1;
    if (h >= sizeof(configured_home) || !options || !n || n > sizeof(listener_settings) ||
        (h && (!home || memchr(home, 0, h))) || heap < 192 || heap > 2048) return -1;
    if (h) memcpy(configured_home, home, h);
    configured_home[h] = '\0';
    snprintf(heap_option, sizeof(heap_option), "-Xmx%dm", (int)heap);
    memcpy(listener_settings, options, n);
    listener_size = n;
#ifdef BEDROCK_BUNDLE
    download_geyser = fetch != 0;
#endif
    return 0;
}

int32_t bridge_bad_config(uint64_t ctx, const uint8_t *error, size_t n) {
    if (api && api->log) api->log(api->host, ctx, CALCITE_V1_LOG_LEVEL_ERROR, error, n);
    return CALCITE_V1_STATUS_BAD_ARGUMENT;
}

static bool apply_settings(JNIEnv *env, jclass bootstrap) {
    jmethodID configure = (*env)->GetStaticMethodID(env, bootstrap, "configure", "([B)V");
    if (threw(env) || !configure || !listener_size) return false;
    jbyteArray data = (*env)->NewByteArray(env, (jsize)listener_size);
    if (threw(env) || !data) return false;
    (*env)->SetByteArrayRegion(env, data, 0, (jsize)listener_size, (const jbyte *)listener_settings);
    if (!threw(env)) {
        (*env)->CallStaticVoidMethod(env, bootstrap, configure, data);
        (*env)->DeleteLocalRef(env, data);
        return !threw(env);
    }
    (*env)->DeleteLocalRef(env, data);
    return false;
}


/* Never retain a Calcite context across a callback. The library stays loaded
 * for the life of the process. Only the launcher touches the Java VM. */
#ifdef _WIN32
static SRWLOCK mutex = SRWLOCK_INIT;
static CONDITION_VARIABLE change = CONDITION_VARIABLE_INIT;
static void lock(void) { AcquireSRWLockExclusive(&mutex); }
static void unlock(void) { ReleaseSRWLockExclusive(&mutex); }
static void signal_change(void) { WakeAllConditionVariable(&change); }
static void until_stopping(void) {
    lock();
    while (!stopping) SleepConditionVariableSRW(&change, &mutex, INFINITE, 0);
    unlock();
}
static void await_cleanup(void) {
    ULONGLONG deadline = GetTickCount64() + STOP_WAIT_MS;
    while (launched && !finished) {
        ULONGLONG now = GetTickCount64();
        if (now >= deadline) break;
        if (!SleepConditionVariableSRW(&change, &mutex, (DWORD)(deadline - now), 0)) break;
    }
}
static bool normal_launch(void) {
    /* Calx does not require a shell32 import library. Fail closed if the
     * system parser is unavailable so replay never starts the JVM. */
    typedef LPWSTR *(WINAPI *ParseCommandLine)(LPCWSTR, int *);
    HMODULE shell = LoadLibraryExW(L"shell32.dll", NULL, LOAD_LIBRARY_SEARCH_SYSTEM32);
    if (!shell) return false;
    ParseCommandLine parse = (ParseCommandLine)GetProcAddress(shell, "CommandLineToArgvW");
    int count = 0;
    LPWSTR *args = parse ? parse(GetCommandLineW(), &count) : NULL;
    FreeLibrary(shell);
    if (!args) return false;
    bool live = count > 0;
    for (int i = 0; i < count; ++i)
        if (!wcscmp(args[i], L"--replay") || !wcsncmp(args[i], L"--replay=", 9)) live = false;
    LocalFree(args);
    return live;
}
#ifndef BEDROCK_BUNDLE
static bool regular_file(const char *name) {
    DWORD attrs = GetFileAttributesA(name);
    return attrs != INVALID_FILE_ATTRIBUTES &&
        !(attrs & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT));
}
#endif

typedef HMODULE Library;
static Library open_vm(void) {
    wchar_t path[32768];
    DWORD n = GetEnvironmentVariableW(L"CALCITE_BEDROCK_JAVA_HOME", path, 32768);
    if (!n && GetLastError() == ERROR_ENVVAR_NOT_FOUND) {
        if (configured_home[0]) {
            int len = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, configured_home, -1, path, 32768);
            if (len < 2) return NULL;
            n = (DWORD)len - 1;
        } else {
            n = GetEnvironmentVariableW(L"JAVA_HOME", path, 32768);
        }
    }
    if (n < 3 || n >= 32768 || path[1] != L':' || (path[2] != L'\\' && path[2] != L'/'))
        return NULL;
    /* Some JDKs keep their C++ runtime one level above jvm.dll. Resolve it
     * without adding a search path to the host process. */
    const wchar_t *parts[] = {
        L"\\bin\\vcruntime140.dll", L"\\bin\\vcruntime140_1.dll",
        L"\\bin\\msvcp140.dll", L"\\bin\\server\\jvm.dll"
    };
    Library vm = NULL;
    for (size_t i = 0; i < sizeof(parts) / sizeof(parts[0]); ++i) {
        if (n + wcslen(parts[i]) >= 32768) return NULL;
        wcscpy_s(path + n, 32768 - n, parts[i]);
        vm = LoadLibraryExW(path, NULL, LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR | LOAD_LIBRARY_SEARCH_SYSTEM32);
    }
    return vm;
}
# define SYMBOL(lib, name) GetProcAddress((lib), (name))
#else
static pthread_mutex_t mutex = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t change = PTHREAD_COND_INITIALIZER;
static void lock(void) { pthread_mutex_lock(&mutex); }
static void unlock(void) { pthread_mutex_unlock(&mutex); }
static void signal_change(void) { pthread_cond_broadcast(&change); }
static void until_stopping(void) {
    lock();
    while (!stopping) pthread_cond_wait(&change, &mutex);
    unlock();
}
static void await_cleanup(void) {
    struct timespec deadline;
    if (clock_gettime(CLOCK_REALTIME, &deadline)) return;
    deadline.tv_sec += STOP_WAIT_MS / 1000;
    deadline.tv_nsec += (STOP_WAIT_MS % 1000) * 1000000L;
    if (deadline.tv_nsec >= 1000000000L) {
        ++deadline.tv_sec;
        deadline.tv_nsec -= 1000000000L;
    }
    while (launched && !finished)
        if (pthread_cond_timedwait(&change, &mutex, &deadline)) break;
}
static bool normal_launch(void) {
    FILE *f = fopen("/proc/self/cmdline", "rb");
    if (!f) return false;
    char arg[10];
    size_t n = 0;
    bool live = true, any = false;
    int c;
    while ((c = fgetc(f)) != EOF) {
        if (c == 0) {
            arg[n] = 0;
            if (!strcmp(arg, "--replay") || !strcmp(arg, "--replay=")) live = false;
            any = true;
            n = 0;
        } else if (n < sizeof(arg) - 1) {
            arg[n++] = (char)c;
        }
    }
    live = live && any && n == 0 && !ferror(f);
    fclose(f);
    return live;
}
#ifndef BEDROCK_BUNDLE
static bool regular_file(const char *name) {
    struct stat st;
    return !lstat(name, &st) && S_ISREG(st.st_mode) && st.st_size != 0;
}
#endif
typedef void *Library;
static Library open_vm(void) {
    char path[4096];
    const char *home = getenv(HOME_ENV);
    if (!home) home = configured_home[0] ? configured_home : getenv("JAVA_HOME");
    if (!home || *home != '/') return NULL;
    int n = snprintf(path, sizeof(path), "%s/lib/server/libjvm.so", home);
    if (n < 0 || (size_t)n >= sizeof(path)) return NULL;
    return dlopen(path, RTLD_NOW | RTLD_LOCAL);
}
# define SYMBOL(lib, name) dlsym((lib), (name))
#endif

static bool should_stop(void) {
    lock();
    bool requested = stopping;
    unlock();
    return requested;
}

/* Fixed messages only. Throwable text may include connection or account data. */
static void note(const char *what) {
    fprintf(stderr, "[bedrock] %s\n", what);
    fflush(stderr);
}
static bool threw(JNIEnv *env) {
    if (!(*env)->ExceptionCheck(env)) return false;
    (*env)->ExceptionClear(env);
    return true;
}

/* The plugin already owns this JVM. Register a private read-only check on
 * the launcher thread instead of attaching a Calcite thread to signal Java. */
static jboolean JNICALL stop_requested(JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
    return should_stop() ? JNI_TRUE : JNI_FALSE;
}

static bool bind_stop_check(JNIEnv *env, jclass bootstrap) {
    JNINativeMethod method = {"stopRequested", "()Z", (void *)stop_requested};
    jint status = (*env)->RegisterNatives(env, bootstrap, &method, 1);
    return !threw(env) && status == JNI_OK;
}

typedef jint (JNICALL *CreateVM)(JavaVM **, void **, void *);
typedef jint (JNICALL *ExistingVMs)(JavaVM **, jsize, jsize *);

static jclass entry_point(JNIEnv *env) {
#ifdef BEDROCK_BUNDLE
    jclass loader = (*env)->DefineClass(env, "org/calcite/bedrock/Bundle", NULL,
                                        (const jbyte *)bundle_class, (jsize)sizeof(bundle_class));
    if (threw(env) || !loader || !bind_stop_check(env, loader)) return NULL;
    jmethodID load = (*env)->GetStaticMethodID(env, loader, "load", "(Z)Ljava/lang/Class;");
    if (threw(env) || !load) return NULL;
    return (jclass)(*env)->CallStaticObjectMethod(env, loader, load,
                                                 download_geyser ? JNI_TRUE : JNI_FALSE);
#else
    return (*env)->FindClass(env, "org/calcite/bedrock/Bootstrap");
#endif
}

static void launch(uint16_t java_port) {
#ifndef BEDROCK_BUNDLE
    if (!regular_file(BRIDGE_JAR) || !regular_file(GEYSER_JAR) || !regular_file(IDENTITY_JAR)) {
        note("Missing one of bridge.jar, geyser.jar or the identity plugin's identity.jar.");
        return;
    }
#endif
    if (getenv("JAVA_TOOL_OPTIONS") || getenv("_JAVA_OPTIONS")) {
        note("Refusing implicit JVM options. Remove JAVA_TOOL_OPTIONS and _JAVA_OPTIONS from this server's environment.");
        return;
    }
    Library lib = open_vm();
    if (!lib) {
        note("Set java_home in plugins/bedrock/config.toml or JAVA_HOME to the root of 64-bit JDK 21.");
        return;
    }
    CreateVM create = (CreateVM)SYMBOL(lib, "JNI_CreateJavaVM");
    ExistingVMs existing = (ExistingVMs)SYMBOL(lib, "JNI_GetCreatedJavaVMs");
    if (!create || !existing) {
        note("The selected JVM lacks the JNI invocation API.");
        return;
    }
    jsize count = 0;
    if (existing(NULL, 0, &count) != JNI_OK || count != 0) {
        note("Cannot claim the process JVM. Restart Calcite with one bridge.");
        return;
    }
    JavaVMOption options[] = {
#ifdef BEDROCK_BUNDLE
        /* No loose server files on the application loader's search path. */
        {"-Djava.class.path=plugins/bedrock/.no-class-path", NULL},
#else
        {"-Djava.class.path=" BRIDGE_JAR SEP GEYSER_JAR SEP IDENTITY_JAR, NULL},
#endif
        {"-Djava.awt.headless=true", NULL},
        {"-Dio.netty.eventLoopThreads=2", NULL},
        {"-XX:ActiveProcessorCount=2", NULL},
        {"-XX:+UseSerialGC", NULL},
#ifndef _WIN32
        /* Shared HotSpot perfdata changes cwd while Calcite saves relative world paths. */
        {"-XX:+PerfDisableSharedMem", NULL},
#endif
        {"-XX:MaxDirectMemorySize=128m", NULL},
        {"-XX:ReservedCodeCacheSize=64m", NULL},
        {"-XX:MaxMetaspaceSize=192m", NULL},
        {"-Xms32m", NULL},
        {heap_option, NULL},
        {"-Xrs", NULL}
    };
    JavaVMInitArgs args = {JNI_VERSION_1_8, (jint)(sizeof(options) / sizeof(options[0])),
                           options, JNI_FALSE};
    JavaVM *vm = NULL;
    JNIEnv *env = NULL;
    if (should_stop()) return;
    jint status = create(&vm, (void **)&env, &args);
    if (status != JNI_OK || !vm || !env) {
        note("JVM initialization failed. Check Java version, available memory and VM ownership.");
        return;
    }
    if (should_stop()) goto detach;
    jclass bootstrap = entry_point(env);
    if (threw(env) || !bootstrap) {
        note("Bridge startup failed. Check both plugin versions, Geyser and the runtime cache.");
    } else {
        jmethodID start = (*env)->GetStaticMethodID(env, bootstrap, "start", "(I)V");
        if (threw(env) || !start) {
            note("Bootstrap.start(int) is missing or failed to initialize.");
        } else {
            jmethodID stop = (*env)->GetStaticMethodID(env, bootstrap, "stop", "()V");
            if (threw(env) || !stop) {
                note("Bootstrap.stop() is missing.");
            } else if (!bind_stop_check(env, bootstrap) || !apply_settings(env, bootstrap)) {
                note("The Bedrock bridge and native plugin must be updated together.");
            } else if (!should_stop()) {
                (*env)->CallStaticVoidMethod(env, bootstrap, start, (jint)java_port);
                bool started = !threw(env);
                if (!started) {
                    note("Bridge startup failed. Check the Bedrock diagnostics and restart Calcite.");
                } else if (!should_stop()) {
                    note("Bridge startup completed.");
                    until_stopping();
                }
                /* Stop is idempotent. A failed start may have already cleaned up. */
                (*env)->CallStaticVoidMethod(env, bootstrap, stop);
                if (threw(env)) {
                    if (started) note("Bridge shutdown failed. Restart the server before retrying.");
                    else note("Bridge startup cleanup failed. Stop Calcite completely before retrying.");
                } else if (started) {
                    note("Bridge shutdown completed.");
                }
            }
        }
        (*env)->DeleteLocalRef(env, bootstrap);
    }
detach:
    /* A native server owns the process and its exit. DestroyJavaVM can wait
     * without bound for guest threads and HotSpot cannot be started twice. */
    if ((*vm)->DetachCurrentThread(vm) != JNI_OK) note("JVM worker could not detach.");
}

#ifdef _WIN32
static unsigned __stdcall worker(void *arg)
#else
static void *worker(void *arg)
#endif
{
    launch(*(const uint16_t *)arg);
    lock();
    finished = true;
    signal_change();
    unlock();
    return 0;
}
static bool start_worker(uint16_t java_port) {
    /* Serialized by the launch lock, never rewritten after a successful spawn. */
    static uint16_t port;
    port = java_port;
#ifdef _WIN32
    uintptr_t thread = _beginthreadex(NULL, 4u << 20, worker, &port, 0, NULL);
    if (!thread) return false;
    CloseHandle((HANDLE)thread);
    return true;
#else
    pthread_t thread;
    pthread_attr_t attr;
    if (pthread_attr_init(&attr)) return false;
    int result = pthread_attr_setstacksize(&attr, 4u << 20);
    if (!result) result = pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    if (!result) result = pthread_create(&thread, &attr, worker, &port);
    pthread_attr_destroy(&attr);
    return !result;
#endif
}

CALCITE_V1_EXPORT uint32_t calcite_v1_plugin_abi(void) {
    return CALCITE_V1_ABI_VERSION;
}

CALCITE_V1_EXPORT uint32_t calcite_v1_bind(const CalciteHostV1 *host) {
    if (!host || host->abi_major != CALCITE_V1_ABI_MAJOR ||
        host->fn_count <= 74 || host->struct_size < offsetof(CalciteHostV1, event_subscribe) + sizeof(host->event_subscribe) ||
        !host->event_subscribe || !host->invocation_input || !host->log) return 0;
    api = host;
    return CALCITE_V1_ABI_VERSION;
}

int32_t bridge_on_load(uint64_t ctx) {
    if (!api) return CALCITE_V1_STATUS_BAD_LAYOUT;
    uint64_t sub = 0;
    int32_t status = api->event_subscribe(api->host, ctx, CALCITE_V1_EVENT_SERVER_STARTED,
                                          CALCITE_V1_PRIORITY_NORMAL, &sub);
    if (status < 0) return status;
    return api->event_subscribe(api->host, ctx, CALCITE_V1_EVENT_SERVER_STOPPING,
                                CALCITE_V1_PRIORITY_NORMAL, &sub);
}

/* A single game_port TAG_Int in an unnamed network NBT compound. No defaults
 * for unconfigured or older hosts. Zero denotes an absent or invalid listener. */
static uint16_t started_game_port(uint64_t ctx, uint32_t input_len) {
    static const uint8_t key[] = {10, 3, 0, 9, 'g','a','m','e','_','p','o','r','t'};
    uint8_t data[sizeof(key) + 4 + 1];
    if (input_len != sizeof(data)) return 0;
    int32_t n = api->invocation_input(api->host, ctx, data, sizeof(data));
    if (n != (int32_t)sizeof(data) || memcmp(data, key, sizeof(key)) != 0) return 0;
    const uint8_t *value = data + sizeof(key);
    if (value[0] || value[1] || value[4]) return 0;
    return (uint16_t)(((uint16_t)value[2] << 8) | value[3]);
}

int32_t bridge_on_call(uint64_t ctx, uint32_t kind, uint64_t target, uint32_t input_len) {
    if (kind != CALCITE_V1_CALL_KIND_EVENT) return CALCITE_V1_STATUS_UNSUPPORTED;
    if (target == CALCITE_V1_EVENT_SERVER_STARTED) {
        if (!normal_launch()) return 0;
        uint16_t port = started_game_port(ctx, input_len);
        if (!port) {
            static const char msg[] = "Bedrock Bridge needs a server with local identity support, trusted-plugins=bedrock,bedrock_identity and local-identity-provider=bedrock_identity. See the setup guide.";
            api->log(api->host, ctx, CALCITE_V1_LOG_LEVEL_ERROR, (const uint8_t *)msg, sizeof(msg) - 1);
            return 0;
        }
        bool failed = false;
        lock();
        if (!launched && !stopping) {
            launched = start_worker(port);
            failed = !launched;
        }
        unlock();
        if (failed) {
            static const char msg[] = "Bedrock worker did not start. Java players can still connect.";
            api->log(api->host, ctx, CALCITE_V1_LOG_LEVEL_ERROR, (const uint8_t *)msg, sizeof(msg) - 1);
        }
    } else if (target == CALCITE_V1_EVENT_SERVER_STOPPING) {
        lock();
        stopping = true;
        signal_change();
        unlock();
    } else {
        return CALCITE_V1_STATUS_UNSUPPORTED;
    }
    return 0;
}

int32_t bridge_on_unload(uint64_t ctx) {
    lock();
    stopping = true;
    signal_change();
    await_cleanup();
    bool overdue = launched && !finished;
    unlock();
    if (overdue) {
        static const char msg[] = "Bedrock cleanup exceeded 3.5 seconds. Fully restart Calcite before reconnecting.";
        api->log(api->host, ctx, CALCITE_V1_LOG_LEVEL_ERROR, (const uint8_t *)msg, sizeof(msg) - 1);
    }
    return 0;
}
