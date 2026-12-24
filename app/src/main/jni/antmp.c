/*
 * an-tunnel multipath JNI shim: hands Android network handles to the tunnel
 * library inside liblinphone (ant_multipath_set_network, see an-tunnel
 * client/include/tunnel/multipath.h). The symbol is looked up at run time so
 * the app still works with an SDK that does not have it.
 */
#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <stdint.h>

#define TAG "AnTunnelMultipath"

typedef void (*set_network_fn)(int path, int64_t handle);

static set_network_fn resolve(void) {
	static set_network_fn fn = NULL;
	static int tried = 0;
	if (fn || tried) return fn;
	tried = 1;
	void *h = dlopen("liblinphone.so", RTLD_NOW | RTLD_NOLOAD);
	if (!h) h = dlopen("liblinphone.so", RTLD_NOW);
	if (h) fn = (set_network_fn)dlsym(h, "ant_multipath_set_network");
	if (!fn) fn = (set_network_fn)dlsym(RTLD_DEFAULT, "ant_multipath_set_network");
	if (!fn) __android_log_print(ANDROID_LOG_WARN, TAG, "ant_multipath_set_network not found in liblinphone.so");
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
