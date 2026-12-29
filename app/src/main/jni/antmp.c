/*
 * an-tunnel multipath JNI shim: hands Android network handles to the tunnel
 * library inside liblinphone (ant_multipath_set_network, see an-tunnel
 * client/include/tunnel/multipath.h), and the multipath mode when Settings
 * change it (ant_multipath_set_mode). The symbols are looked up at run time so
 * the app still works with an SDK that does not have them.
 */
#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <stdint.h>

#define TAG "AnTunnelMultipath"

typedef void (*set_network_fn)(int path, int64_t handle);
typedef void (*set_mode_fn)(int mode);

static void *lookup(const char *name) {
	void *fn = NULL;
	void *h = dlopen("liblinphone.so", RTLD_NOW | RTLD_NOLOAD);
	if (!h) h = dlopen("liblinphone.so", RTLD_NOW);
	if (h) fn = dlsym(h, name);
	if (!fn) fn = dlsym(RTLD_DEFAULT, name);
	if (!fn) __android_log_print(ANDROID_LOG_WARN, TAG, "%s not found in liblinphone.so", name);
	return fn;
}

static set_network_fn resolve(void) {
	static set_network_fn fn = NULL;
	static int tried = 0;
	if (fn || tried) return fn;
	tried = 1;
	fn = (set_network_fn)lookup("ant_multipath_set_network");
	return fn;
}

static set_mode_fn resolveMode(void) {
	static set_mode_fn fn = NULL;
	static int tried = 0;
	if (fn || tried) return fn;
	tried = 1;
	fn = (set_mode_fn)lookup("ant_multipath_set_mode");
	return fn;
}

JNIEXPORT jboolean JNICALL Java_org_linphone_core_TunnelMultipath_nativeSetNetwork(JNIEnv *env, jclass cls, jint path,
                                                                                    jlong handle) {
	(void)env;
	(void)cls;
	set_network_fn fn = resolve();
	if (!fn) return JNI_FALSE;
	fn((int)path, (int64_t)handle);
	__android_log_print(ANDROID_LOG_INFO, TAG, "ant_multipath_set_network(%d, %lld)", (int)path, (long long)handle);
	return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_org_linphone_core_TunnelMultipath_nativeSetMode(JNIEnv *env, jclass cls, jint mode) {
	(void)env;
	(void)cls;
	set_mode_fn fn = resolveMode();
	if (!fn) return JNI_FALSE;
	fn((int)mode);
	__android_log_print(ANDROID_LOG_INFO, TAG, "ant_multipath_set_mode(%d)", (int)mode);
	return JNI_TRUE;
}
