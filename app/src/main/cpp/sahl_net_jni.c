#include <getopt.h>
#include <jni.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#include "hev-main.h"
#include "params.h"

extern int ciadpi_entry_main(int argc, char **argv);
extern int server_fd;
extern void sahl_set_block_quic(int enabled);
extern uint64_t sahl_get_quic_blocked_count(void);

static atomic_int g_proxy_running = 0;
static atomic_int g_proxy_stop_requested = 0;
static atomic_int g_tunnel_running = 0;
static struct params g_default_params;
static int g_default_params_saved = 0;

int sahl_proxy_should_stop(void) {
    return atomic_load(&g_proxy_stop_requested);
}

JNIEXPORT jint JNICALL
Java_com_sahl_tools_SahlWifiFixNative_nativeStartProxy(
    JNIEnv *env,
    jobject thiz,
    jobjectArray jargs
) {
    (void)thiz;
    int expected = 0;
    if (!atomic_compare_exchange_strong(&g_proxy_running, &expected, 1)) {
        return -1;
    }

    atomic_store(&g_proxy_stop_requested, 0);
    server_fd = -1;

    if (!g_default_params_saved) {
        memcpy(&g_default_params, &params, sizeof(struct params));
        g_default_params_saved = 1;
    } else {
        memcpy(&params, &g_default_params, sizeof(struct params));
    }
    optind = 0;

    jsize argc = (*env)->GetArrayLength(env, jargs);
    char **argv = (char **)calloc((size_t)argc + 1, sizeof(char *));
    if (!argv) {
        atomic_store(&g_proxy_running, 0);
        return -1;
    }

    for (jsize i = 0; i < argc; i++) {
        jstring jstr = (jstring)(*env)->GetObjectArrayElement(env, jargs, i);
        const char *utf = (*env)->GetStringUTFChars(env, jstr, NULL);
        argv[i] = utf ? strdup(utf) : strdup("");
        if (utf) (*env)->ReleaseStringUTFChars(env, jstr, utf);
        (*env)->DeleteLocalRef(env, jstr);
    }

    int rc = ciadpi_entry_main((int)argc, argv);
    server_fd = -1;

    for (jsize i = 0; i < argc; i++) {
        free(argv[i]);
    }
    free(argv);

    atomic_store(&g_proxy_running, 0);
    return (jint)rc;
}

JNIEXPORT void JNICALL
Java_com_sahl_tools_SahlWifiFixNative_nativeStopProxy(
    JNIEnv *env,
    jobject thiz
) {
    (void)env;
    (void)thiz;
    atomic_store(&g_proxy_stop_requested, 1);
    int fd = server_fd;
    if (atomic_load(&g_proxy_running) && fd >= 0) {
        shutdown(fd, SHUT_RDWR);
    }
}

JNIEXPORT jint JNICALL
Java_com_sahl_tools_SahlWifiFixNative_nativeStartTunnel(
    JNIEnv *env,
    jobject thiz,
    jstring jconfigYaml,
    jint tunFd,
    jboolean blockQuic
) {
    (void)thiz;
    int expected = 0;
    if (!atomic_compare_exchange_strong(&g_tunnel_running, &expected, 1)) {
        return -1;
    }

    int dupFd = dup((int)tunFd);
    if (dupFd < 0) {
        atomic_store(&g_tunnel_running, 0);
        return -1;
    }

    sahl_set_block_quic(blockQuic == JNI_TRUE ? 1 : 0);

    const char *cfg = (*env)->GetStringUTFChars(env, jconfigYaml, NULL);
    int rc = -1;
    if (cfg) {
        size_t len = strlen(cfg);
        rc = hev_socks5_tunnel_main_from_str((const unsigned char *)cfg, (unsigned int)len, dupFd);
        (*env)->ReleaseStringUTFChars(env, jconfigYaml, cfg);
    }

    close(dupFd);
    sahl_set_block_quic(0);
    atomic_store(&g_tunnel_running, 0);
    return (jint)rc;
}

JNIEXPORT void JNICALL
Java_com_sahl_tools_SahlWifiFixNative_nativeStopTunnel(
    JNIEnv *env,
    jobject thiz
) {
    (void)env;
    (void)thiz;
    if (atomic_load(&g_tunnel_running)) {
        hev_socks5_tunnel_quit();
    }
}

JNIEXPORT jlong JNICALL
Java_com_sahl_tools_SahlWifiFixNative_nativeGetQuicBlockedCount(
    JNIEnv *env,
    jobject thiz
) {
    (void)env;
    (void)thiz;
    return (jlong)sahl_get_quic_blocked_count();
}
