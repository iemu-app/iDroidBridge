// SPDX-License-Identifier: Apache-2.0
//
// A surface carries a sideband stream that names the region of the guest's
// screen the host fills with a view of its own (a WebView's web view, the
// native home screen): the guest's composer clears that region and reports it
// to the host. The stream's handle holds no file descriptor and two ints, the
// "KHOL" magic and the region's id.

#include <jni.h>
#include <stdlib.h>

#include <android/log.h>
#include <android/native_window_jni.h>
#include <system/window.h>

#define HOST_LAYER_MAGIC 0x4c4f484b

JNIEXPORT jint JNICALL Java_app_iemu_idroid_sideband_Sideband_set(
        JNIEnv* env, jclass clazz, jobject surface, jint id) {
    (void)clazz;
    ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
    if (window == NULL) return -1;
    native_handle_t* handle = calloc(1, sizeof(native_handle_t) + 2 * sizeof(int));
    if (handle == NULL) {
        ANativeWindow_release(window);
        return -1;
    }
    handle->version = sizeof(native_handle_t);
    handle->numFds = 0;
    handle->numInts = 2;
    handle->data[0] = HOST_LAYER_MAGIC;
    handle->data[1] = id;
    // The surface sends a copy of the handle to SurfaceFlinger.
    int result = native_window_set_sideband_stream(window, handle);
    free(handle);
    ANativeWindow_release(window);
    if (result != 0) {
        __android_log_print(ANDROID_LOG_WARN, "IDroidSideband", "sideband %d: %d", id, result);
    }
    return result;
}
