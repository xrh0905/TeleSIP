#pragma once

#include <stdbool.h>
#include <android/native_window.h>

#ifdef __cplusplus
extern "C" {
#endif

enum {
    TS_SURFACE_DISPLAY = 0,
    TS_SURFACE_PREVIEW = 1,
};

struct video;

/* Register the "android" vidisp and vidsrc modules with baresip. */
int ts_android_video_register(void);
void ts_android_video_unregister(void);

/* Provided by calls.c: call UUID for one baresip video object. */
const char *ts_call_id_for_video(const struct video *v);

/* Surface handoff store (JNI thread -> engine thread).
 * Put takes ownership of one ANativeWindow reference. A NULL window records
 * a pending clear request for that id/kind. */
void ts_surface_store_put(const char *id, int kind, ANativeWindow *window);
ANativeWindow *ts_surface_store_take(const char *id, int kind, bool *present);
void ts_surface_store_clear(void);

/* Engine-thread window registry (keys are call UUID strings). */
void ts_android_window_set(const char *id, int kind, ANativeWindow *window);
/* Returns an acquired reference; the caller must call ANativeWindow_release. */
ANativeWindow *ts_android_window_get(const char *id, int kind);
void ts_android_window_clear(const char *id);

#ifdef __cplusplus
}
#endif
