#include <errno.h>
#include <limits.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <unistd.h>

#include <android/log.h>
#include <android/looper.h>
#include <android/native_window.h>

#include <EGL/egl.h>
#include <GLES2/gl2.h>

#include <camera/NdkCameraCaptureSession.h>
#include <camera/NdkCameraDevice.h>
#include <camera/NdkCameraManager.h>
#include <camera/NdkCameraMetadata.h>
#include <camera/NdkCaptureRequest.h>
#include <media/NdkImage.h>
#include <media/NdkImageReader.h>

#include <re.h>
#include <rem.h>
#include <baresip.h>

#include "android_video.h"

#define LOG_TAG "TeleSIPVideo"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

#define TS_VIDEO_ID_MAX 64
#define TS_SURFACE_SLOTS 32
#define TS_WINDOW_SLOTS 32

static void id_copy(char dst[TS_VIDEO_ID_MAX], const char *src)
{
    if (!src) {
        dst[0] = '\0';
        return;
    }
    strncpy(dst, src, TS_VIDEO_ID_MAX - 1);
    dst[TS_VIDEO_ID_MAX - 1] = '\0';
}

static const char *video_call_id_refresh(const struct video *v,
                                         char id[TS_VIDEO_ID_MAX])
{
    const char *cid;

    if (!v)
        return NULL;
    cid = ts_call_id_for_video(v);
    if (!cid || !cid[0])
        return NULL;
    id_copy(id, cid);
    return id;
}

/* ------------------------------------------------------------------------- */
/* Surface handoff store (JNI thread -> engine thread)                       */
/* ------------------------------------------------------------------------- */

struct ts_surface_entry {
    bool used;
    char id[TS_VIDEO_ID_MAX];
    int kind;
    ANativeWindow *window;
};

static pthread_mutex_t g_surface_mu = PTHREAD_MUTEX_INITIALIZER;
static struct ts_surface_entry g_surface_slots[TS_SURFACE_SLOTS];

void ts_surface_store_put(const char *id, int kind, ANativeWindow *window)
{
    int free_idx = -1;

    if (!id || !id[0] || (kind != TS_SURFACE_DISPLAY &&
                          kind != TS_SURFACE_PREVIEW)) {
        if (window)
            ANativeWindow_release(window);
        return;
    }

    pthread_mutex_lock(&g_surface_mu);
    for (int i = 0; i < TS_SURFACE_SLOTS; i++) {
        struct ts_surface_entry *e = &g_surface_slots[i];

        if (e->used && e->kind == kind && strcmp(e->id, id) == 0) {
            if (e->window && e->window != window)
                ANativeWindow_release(e->window);
            e->window = window;
            pthread_mutex_unlock(&g_surface_mu);
            return;
        }
        if (!e->used && free_idx < 0)
            free_idx = i;
    }

    if (free_idx < 0) {
        /* Full store: drop the oldest-looking slot (first). */
        free_idx = 0;
        if (g_surface_slots[free_idx].window)
            ANativeWindow_release(g_surface_slots[free_idx].window);
    }

    memset(&g_surface_slots[free_idx], 0, sizeof(g_surface_slots[free_idx]));
    g_surface_slots[free_idx].used = true;
    id_copy(g_surface_slots[free_idx].id, id);
    g_surface_slots[free_idx].kind = kind;
    g_surface_slots[free_idx].window = window;
    pthread_mutex_unlock(&g_surface_mu);
}

ANativeWindow *ts_surface_store_take(const char *id, int kind, bool *present)
{
    ANativeWindow *window = NULL;

    if (present)
        *present = false;
    if (!id || !id[0] || !present)
        return NULL;

    pthread_mutex_lock(&g_surface_mu);
    for (int i = 0; i < TS_SURFACE_SLOTS; i++) {
        struct ts_surface_entry *e = &g_surface_slots[i];

        if (e->used && e->kind == kind && strcmp(e->id, id) == 0) {
            window = e->window;
            e->window = NULL;
            e->used = false;
            e->id[0] = '\0';
            *present = true;
            break;
        }
    }
    pthread_mutex_unlock(&g_surface_mu);
    return window;
}

void ts_surface_store_clear(void)
{
    pthread_mutex_lock(&g_surface_mu);
    for (int i = 0; i < TS_SURFACE_SLOTS; i++) {
        struct ts_surface_entry *e = &g_surface_slots[i];

        if (e->used && e->window)
            ANativeWindow_release(e->window);
        memset(e, 0, sizeof(*e));
    }
    pthread_mutex_unlock(&g_surface_mu);
}

/* ------------------------------------------------------------------------- */
/* Engine-thread window registry                                             */
/* ------------------------------------------------------------------------- */

struct ts_window_slot {
    bool used;
    char id[TS_VIDEO_ID_MAX];
    ANativeWindow *win[2];
};

static pthread_mutex_t g_window_mu = PTHREAD_MUTEX_INITIALIZER;
static struct ts_window_slot g_window_slots[TS_WINDOW_SLOTS];

static struct ts_window_slot *window_find_locked(const char *id)
{
    if (!id || !id[0])
        return NULL;
    for (int i = 0; i < TS_WINDOW_SLOTS; i++) {
        if (g_window_slots[i].used && strcmp(g_window_slots[i].id, id) == 0)
            return &g_window_slots[i];
    }
    return NULL;
}

void ts_android_window_set(const char *id, int kind, ANativeWindow *window)
{
    if (!id || !id[0] || (kind != TS_SURFACE_DISPLAY &&
                          kind != TS_SURFACE_PREVIEW)) {
        if (window)
            ANativeWindow_release(window);
        return;
    }

    pthread_mutex_lock(&g_window_mu);
    struct ts_window_slot *slot = window_find_locked(id);

    if (!slot && window) {
        for (int i = 0; i < TS_WINDOW_SLOTS; i++) {
            if (!g_window_slots[i].used) {
                slot = &g_window_slots[i];
                slot->used = true;
                id_copy(slot->id, id);
                slot->win[0] = NULL;
                slot->win[1] = NULL;
                break;
            }
        }
    }

    if (!slot) {
        pthread_mutex_unlock(&g_window_mu);
        if (window)
            ANativeWindow_release(window);
        return;
    }

    if (slot->win[kind] && slot->win[kind] != window)
        ANativeWindow_release(slot->win[kind]);
    slot->win[kind] = window;

    if (!slot->win[0] && !slot->win[1]) {
        slot->used = false;
        slot->id[0] = '\0';
    }
    pthread_mutex_unlock(&g_window_mu);
}

ANativeWindow *ts_android_window_get(const char *id, int kind)
{
    ANativeWindow *window = NULL;

    if (!id || !id[0] || (kind != TS_SURFACE_DISPLAY &&
                          kind != TS_SURFACE_PREVIEW))
        return NULL;

    pthread_mutex_lock(&g_window_mu);
    struct ts_window_slot *slot = window_find_locked(id);
    if (slot && slot->win[kind]) {
        // Give the caller its own reference so replacing or clearing the
        // window cannot free it while EGL is using it.
        window = slot->win[kind];
        ANativeWindow_acquire(window);
    }
    pthread_mutex_unlock(&g_window_mu);
    return window;
}

void ts_android_window_clear(const char *id)
{
    if (!id || !id[0])
        return;

    pthread_mutex_lock(&g_window_mu);
    for (int i = 0; i < TS_WINDOW_SLOTS; i++) {
        struct ts_window_slot *slot = &g_window_slots[i];

        if (!slot->used || strcmp(slot->id, id) != 0)
            continue;
        if (slot->win[0])
            ANativeWindow_release(slot->win[0]);
        if (slot->win[1])
            ANativeWindow_release(slot->win[1]);
        memset(slot, 0, sizeof(*slot));
        break;
    }
    pthread_mutex_unlock(&g_window_mu);
}

static void windows_clear_all(void)
{
    pthread_mutex_lock(&g_window_mu);
    for (int i = 0; i < TS_WINDOW_SLOTS; i++) {
        struct ts_window_slot *slot = &g_window_slots[i];

        if (slot->win[0])
            ANativeWindow_release(slot->win[0]);
        if (slot->win[1])
            ANativeWindow_release(slot->win[1]);
        memset(slot, 0, sizeof(*slot));
    }
    pthread_mutex_unlock(&g_window_mu);
}

/* ------------------------------------------------------------------------- */
/* Pixel conversion to RGBA                                                  */
/* ------------------------------------------------------------------------- */

static inline uint8_t clamp_u8(int v)
{
    if (v < 0)
        return 0;
    if (v > 255)
        return 255;
    return (uint8_t)v;
}

static inline void store_yuv(uint8_t *dst, int y, int u, int v)
{
    int c = y - 16;
    int d = u - 128;
    int e = v - 128;

    dst[0] = clamp_u8((298 * c + 409 * e + 128) >> 8);
    dst[1] = clamp_u8((298 * c - 100 * d - 208 * e + 128) >> 8);
    dst[2] = clamp_u8((298 * c + 516 * d + 128) >> 8);
    dst[3] = 255;
}

static int convert_to_rgba(const struct vidframe *vf, uint8_t **bufp,
                           size_t *capp, int *out_w, int *out_h)
{
    int w, h;
    size_t need;
    uint8_t *dst;
    unsigned ox, oy;

    if (!vf || !vf->data[0])
        return EINVAL;
    w = (int)vf->size.w;
    h = (int)vf->size.h;
    if (w <= 0 || h <= 0 || w > 8192 || h > 8192)
        return EINVAL;

    need = (size_t)w * (size_t)h * 4u;
    if (need > *capp) {
        uint8_t *nb = realloc(*bufp, need);
        if (!nb)
            return ENOMEM;
        *bufp = nb;
        *capp = need;
    }
    dst = *bufp;
    ox = vf->xoffs;
    oy = vf->yoffs;

    switch (vf->fmt) {
    case VID_FMT_RGB32: {
        const uint8_t *src = vf->data[0];
        int ls = vf->linesize[0];

        for (int y = 0; y < h; y++) {
            const uint8_t *s = src + (size_t)(oy + (unsigned)y) * (size_t)ls +
                               (size_t)ox * 4u;
            uint8_t *d = dst + (size_t)y * (size_t)w * 4u;
            for (int x = 0; x < w; x++) {
                d[x * 4 + 0] = s[x * 4 + 0];
                d[x * 4 + 1] = s[x * 4 + 1];
                d[x * 4 + 2] = s[x * 4 + 2];
                d[x * 4 + 3] = 255;
            }
        }
        break;
    }
    case VID_FMT_YUV420P: {
        if (!vf->data[1] || !vf->data[2])
            return EINVAL;
        const uint8_t *yp = vf->data[0];
        const uint8_t *up = vf->data[1];
        const uint8_t *vp = vf->data[2];
        int yl = vf->linesize[0];
        int ul = vf->linesize[1];
        int vl = vf->linesize[2];

        for (int y = 0; y < h; y++) {
            unsigned sy = oy + (unsigned)y;
            const uint8_t *yr = yp + (size_t)sy * (size_t)yl + ox;
            const uint8_t *ur = up + (size_t)(sy / 2u) * (size_t)ul + ox / 2u;
            const uint8_t *vr = vp + (size_t)(sy / 2u) * (size_t)vl + ox / 2u;
            uint8_t *d = dst + (size_t)y * (size_t)w * 4u;

            for (int x = 0; x < w; x++) {
                unsigned ci = ((unsigned)x + ox) / 2u;
                store_yuv(d + (size_t)x * 4u, yr[x], ur[ci], vr[ci]);
            }
        }
        break;
    }
    case VID_FMT_NV12:
    case VID_FMT_NV21: {
        if (!vf->data[1])
            return EINVAL;
        const uint8_t *yp = vf->data[0];
        const uint8_t *uvp = vf->data[1];
        int yl = vf->linesize[0];
        int uvl = vf->linesize[1];
        int u_off = (vf->fmt == VID_FMT_NV12) ? 0 : 1;
        int v_off = 1 - u_off;

        for (int y = 0; y < h; y++) {
            unsigned sy = oy + (unsigned)y;
            const uint8_t *yr = yp + (size_t)sy * (size_t)yl + ox;
            const uint8_t *uvr = uvp + (size_t)(sy / 2u) * (size_t)uvl +
                                 (size_t)(ox / 2u) * 2u;
            uint8_t *d = dst + (size_t)y * (size_t)w * 4u;

            for (int x = 0; x < w; x++) {
                unsigned ci = ((unsigned)x) / 2u;
                const uint8_t *uv = uvr + (size_t)ci * 2u;
                store_yuv(d + (size_t)x * 4u, yr[x], uv[u_off], uv[v_off]);
            }
        }
        break;
    }
    case VID_FMT_YUV422P: {
        if (!vf->data[1] || !vf->data[2])
            return EINVAL;
        const uint8_t *yp = vf->data[0];
        const uint8_t *up = vf->data[1];
        const uint8_t *vp = vf->data[2];
        int yl = vf->linesize[0];
        int ul = vf->linesize[1];
        int vl = vf->linesize[2];

        for (int y = 0; y < h; y++) {
            unsigned sy = oy + (unsigned)y;
            const uint8_t *yr = yp + (size_t)sy * (size_t)yl + ox;
            const uint8_t *ur = up + (size_t)sy * (size_t)ul + ox / 2u;
            const uint8_t *vr = vp + (size_t)sy * (size_t)vl + ox / 2u;
            uint8_t *d = dst + (size_t)y * (size_t)w * 4u;

            for (int x = 0; x < w; x++) {
                unsigned ci = ((unsigned)x + ox) / 2u;
                store_yuv(d + (size_t)x * 4u, yr[x], ur[ci], vr[ci]);
            }
        }
        break;
    }
    case VID_FMT_YUV444P: {
        if (!vf->data[1] || !vf->data[2])
            return EINVAL;
        const uint8_t *yp = vf->data[0];
        const uint8_t *up = vf->data[1];
        const uint8_t *vp = vf->data[2];
        int yl = vf->linesize[0];
        int ul = vf->linesize[1];
        int vl = vf->linesize[2];

        for (int y = 0; y < h; y++) {
            unsigned sy = oy + (unsigned)y;
            const uint8_t *yr = yp + (size_t)sy * (size_t)yl + ox;
            const uint8_t *ur = up + (size_t)sy * (size_t)ul + ox;
            const uint8_t *vr = vp + (size_t)sy * (size_t)vl + ox;
            uint8_t *d = dst + (size_t)y * (size_t)w * 4u;

            for (int x = 0; x < w; x++) {
                store_yuv(d + (size_t)x * 4u, yr[x], ur[x], vr[x]);
            }
        }
        break;
    }
    default:
        return EINVAL;
    }

    *out_w = w;
    *out_h = h;
    return 0;
}

/* ------------------------------------------------------------------------- */
/* EGL + GLES2 renderer                                                      */
/* ------------------------------------------------------------------------- */

struct ts_renderer {
    EGLDisplay dpy;
    EGLContext ctx;
    EGLSurface surf;
    EGLConfig cfg;
    ANativeWindow *win; /* borrowed identity of window bound to surf */
    int surf_w;
    int surf_h;
    int geom_w;
    int geom_h;
    GLuint prog;
    GLuint tex;
    GLint u_tex;
    int tex_w;
    int tex_h;
    uint8_t *rgba;
    size_t rgba_cap;
    int img_w;
    int img_h;
};

static pthread_mutex_t g_egl_mu = PTHREAD_MUTEX_INITIALIZER;

static const char *const k_vertex_shader =
    "attribute vec4 a_pos;\n"
    "attribute vec2 a_tex;\n"
    "varying vec2 v_tex;\n"
    "void main() {\n"
    "    gl_Position = vec4(a_pos.xy, 0.0, 1.0);\n"
    "    v_tex = a_tex;\n"
    "}\n";

static const char *const k_fragment_shader =
    "precision mediump float;\n"
    "varying vec2 v_tex;\n"
    "uniform sampler2D u_tex;\n"
    "void main() {\n"
    "    gl_FragColor = texture2D(u_tex, v_tex);\n"
    "}\n";

static GLuint compile_shader(GLenum type, const char *src)
{
    GLuint shader = glCreateShader(type);
    GLint ok = 0;

    if (!shader)
        return 0;
    glShaderSource(shader, 1, &src, NULL);
    glCompileShader(shader);
    glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[256];

        log[0] = '\0';
        glGetShaderInfoLog(shader, (GLsizei)sizeof(log), NULL, log);
        LOGE("shader compile failed: %s", log);
        glDeleteShader(shader);
        return 0;
    }
    return shader;
}

static int gl_setup(struct ts_renderer *r)
{
    GLuint vs, fs, prog;
    GLint ok = 0;

    vs = compile_shader(GL_VERTEX_SHADER, k_vertex_shader);
    if (!vs)
        return ENODEV;
    fs = compile_shader(GL_FRAGMENT_SHADER, k_fragment_shader);
    if (!fs) {
        glDeleteShader(vs);
        return ENODEV;
    }

    prog = glCreateProgram();
    if (!prog) {
        glDeleteShader(vs);
        glDeleteShader(fs);
        return ENODEV;
    }
    glAttachShader(prog, vs);
    glAttachShader(prog, fs);
    glBindAttribLocation(prog, 0, "a_pos");
    glBindAttribLocation(prog, 1, "a_tex");
    glLinkProgram(prog);
    glDeleteShader(vs);
    glDeleteShader(fs);
    glGetProgramiv(prog, GL_LINK_STATUS, &ok);
    if (!ok) {
        char log[256];

        log[0] = '\0';
        glGetProgramInfoLog(prog, (GLsizei)sizeof(log), NULL, log);
        LOGE("program link failed: %s", log);
        glDeleteProgram(prog);
        return ENODEV;
    }
    r->prog = prog;
    r->u_tex = glGetUniformLocation(prog, "u_tex");

    glGenTextures(1, &r->tex);
    if (!r->tex) {
        glDeleteProgram(prog);
        r->prog = 0;
        return ENODEV;
    }
    glBindTexture(GL_TEXTURE_2D, r->tex);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    r->tex_w = 0;
    r->tex_h = 0;
    return 0;
}

static void renderer_reset_egl(struct ts_renderer *r)
{
    if (r->dpy != EGL_NO_DISPLAY) {
        eglMakeCurrent(r->dpy, EGL_NO_SURFACE, EGL_NO_SURFACE,
                       EGL_NO_CONTEXT);
        if (r->surf != EGL_NO_SURFACE)
            eglDestroySurface(r->dpy, r->surf);
        if (r->ctx != EGL_NO_CONTEXT)
            eglDestroyContext(r->dpy, r->ctx);
    }
    r->dpy = EGL_NO_DISPLAY;
    r->ctx = EGL_NO_CONTEXT;
    r->surf = EGL_NO_SURFACE;
    r->cfg = NULL;
    r->win = NULL;
    r->surf_w = 0;
    r->surf_h = 0;
    r->geom_w = 0;
    r->geom_h = 0;
    r->prog = 0;
    r->tex = 0;
    r->u_tex = -1;
    r->tex_w = 0;
    r->tex_h = 0;
}

static void renderer_free(struct ts_renderer *r)
{
    renderer_reset_egl(r);
    free(r->rgba);
    r->rgba = NULL;
    r->rgba_cap = 0;
    r->img_w = 0;
    r->img_h = 0;
}

static int renderer_setup_egl(struct ts_renderer *r, ANativeWindow *win,
                              int geom_w, int geom_h)
{
    EGLDisplay dpy;
    EGLContext ctx;
    EGLConfig cfg;
    EGLSurface surf;
    EGLint maj = 0, min = 0;
    EGLint cfg_n = 0;
    EGLint sw = geom_w, sh = geom_h;
    int32_t gerr;

    static const EGLint cfg_attr[] = {
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
        EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
        EGL_RED_SIZE, 8,
        EGL_GREEN_SIZE, 8,
        EGL_BLUE_SIZE, 8,
        EGL_ALPHA_SIZE, 8,
        EGL_NONE,
    };
    static const EGLint ctx_attr[] = {
        EGL_CONTEXT_CLIENT_VERSION, 2,
        EGL_NONE,
    };

    pthread_mutex_lock(&g_egl_mu);
    dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (dpy == EGL_NO_DISPLAY) {
        pthread_mutex_unlock(&g_egl_mu);
        return ENODEV;
    }
    if (!eglInitialize(dpy, &maj, &min)) {
        pthread_mutex_unlock(&g_egl_mu);
        return ENODEV;
    }
    eglBindAPI(EGL_OPENGL_ES_API);
    if (!eglChooseConfig(dpy, cfg_attr, &cfg, 1, &cfg_n) || cfg_n < 1) {
        pthread_mutex_unlock(&g_egl_mu);
        return ENODEV;
    }
    ctx = eglCreateContext(dpy, cfg, EGL_NO_CONTEXT, ctx_attr);
    pthread_mutex_unlock(&g_egl_mu);
    if (ctx == EGL_NO_CONTEXT)
        return ENODEV;

    r->dpy = dpy;
    r->cfg = cfg;
    r->ctx = ctx;
    r->win = win;
    r->geom_w = geom_w;
    r->geom_h = geom_h;

    gerr = ANativeWindow_setBuffersGeometry(win, geom_w, geom_h,
                                            WINDOW_FORMAT_RGBA_8888);
    if (gerr != 0)
        LOGW("setBuffersGeometry(%dx%d) failed: %d", geom_w, geom_h,
             (int)gerr);

    surf = eglCreateWindowSurface(dpy, cfg, win, NULL);
    if (surf == EGL_NO_SURFACE)
        return ENODEV;
    r->surf = surf;

    if (eglQuerySurface(dpy, surf, EGL_WIDTH, &sw) && sw > 0)
        r->surf_w = (int)sw;
    else
        r->surf_w = geom_w;
    if (eglQuerySurface(dpy, surf, EGL_HEIGHT, &sh) && sh > 0)
        r->surf_h = (int)sh;
    else
        r->surf_h = geom_h;
    if (r->surf_w <= 0)
        r->surf_w = geom_w;
    if (r->surf_h <= 0)
        r->surf_h = geom_h;

    if (!eglMakeCurrent(dpy, surf, surf, ctx))
        return ENODEV;
    if (gl_setup(r) != 0) {
        eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        return ENODEV;
    }
    return 0;
}

static void renderer_render(struct ts_renderer *r, ANativeWindow *win,
                            int geom_w, int geom_h,
                            const struct vidframe *vf)
{
    static const GLfloat verts[] = {
        /* x,    y,    u,    v   */
        -1.0f, -1.0f, 0.0f, 1.0f,
         1.0f, -1.0f, 1.0f, 1.0f,
        -1.0f,  1.0f, 0.0f, 0.0f,
         1.0f,  1.0f, 1.0f, 0.0f,
    };
    int fw, fh, sw, sh, dw, dh, dx, dy;
    double fa, da;
    EGLBoolean swapped;

    if (!win || geom_w <= 0 || geom_h <= 0)
        return;
    if (convert_to_rgba(vf, &r->rgba, &r->rgba_cap, &r->img_w,
                        &r->img_h) != 0)
        return;

    if (r->dpy == EGL_NO_DISPLAY || r->surf == EGL_NO_SURFACE ||
        r->win != win || r->geom_w != geom_w || r->geom_h != geom_h) {
        renderer_reset_egl(r);
        if (renderer_setup_egl(r, win, geom_w, geom_h) != 0) {
            renderer_reset_egl(r);
            return;
        }
    }
    // The context may have been bound to another surface on this thread
    // (or released after a previous draw). Bind it before every frame.
    if (!eglMakeCurrent(r->dpy, r->surf, r->surf, r->ctx)) {
        renderer_reset_egl(r);
        return;
    }

    fw = r->img_w;
    fh = r->img_h;
    sw = r->surf_w;
    sh = r->surf_h;
    if (fw <= 0 || fh <= 0 || sw <= 0 || sh <= 0) {
        renderer_reset_egl(r);
        return;
    }

    /* Letterbox the frame inside the surface, preserving aspect ratio. */
    fa = (double)fw / (double)fh;
    da = (double)sw / (double)sh;
    if (da > fa) {
        dh = sh;
        dw = (int)((double)sh * fa + 0.5);
    } else {
        dw = sw;
        dh = (int)((double)sw / fa + 0.5);
    }
    if (dw < 1)
        dw = 1;
    if (dw > sw)
        dw = sw;
    if (dh < 1)
        dh = 1;
    if (dh > sh)
        dh = sh;
    dx = (sw - dw) / 2;
    dy = (sh - dh) / 2;

    glViewport(0, 0, sw, sh);
    glDisable(GL_BLEND);
    glDisable(GL_DEPTH_TEST);
    glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
    glClear(GL_COLOR_BUFFER_BIT);

    glViewport(dx, dy, dw, dh);
    glUseProgram(r->prog);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, r->tex);
    glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
    if (r->tex_w != fw || r->tex_h != fh) {
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, fw, fh, 0, GL_RGBA,
                     GL_UNSIGNED_BYTE, NULL);
        r->tex_w = fw;
        r->tex_h = fh;
    }
    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, fw, fh, GL_RGBA,
                    GL_UNSIGNED_BYTE, r->rgba);
    glUniform1i(r->u_tex, 0);

    glEnableVertexAttribArray(0);
    glEnableVertexAttribArray(1);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(GLfloat),
                          verts);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(GLfloat),
                          verts + 2);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    glDisableVertexAttribArray(0);
    glDisableVertexAttribArray(1);

    swapped = eglSwapBuffers(r->dpy, r->surf);
    // Keep the context current for the next frame; reset detaches it.
    if (!swapped)
        renderer_reset_egl(r);
}

/* ------------------------------------------------------------------------- */
/* Android display module (vidisp)                                           */
/* ------------------------------------------------------------------------- */

struct vidisp_st {
    struct video *video;
    char id[TS_VIDEO_ID_MAX];
    pthread_mutex_t lock;
    bool lock_ready;
    struct ts_renderer renderer;
};

static void vidisp_release_locked(struct vidisp_st *st)
{
    renderer_free(&st->renderer);
}

static void vidisp_destructor(void *arg)
{
    struct vidisp_st *st = arg;

    if (st->lock_ready) {
        pthread_mutex_lock(&st->lock);
        vidisp_release_locked(st);
        pthread_mutex_unlock(&st->lock);
        pthread_mutex_destroy(&st->lock);
    }
}

static int android_vidisp_alloc(struct vidisp_st **vsp,
                                const struct vidisp *vd,
                                struct vidisp_prm *prm, const char *dev,
                                vidisp_resize_h *resizeh, void *arg)
{
    struct vidisp_st *st;

    (void)vd;
    (void)prm;
    (void)dev;
    (void)resizeh;
    if (!vsp)
        return EINVAL;

    st = mem_zalloc(sizeof(*st), vidisp_destructor);
    if (!st)
        return ENOMEM;

    memset(&st->renderer, 0, sizeof(st->renderer));
    st->renderer.dpy = EGL_NO_DISPLAY;
    st->renderer.ctx = EGL_NO_CONTEXT;
    st->renderer.surf = EGL_NO_SURFACE;
    st->renderer.u_tex = -1;

    if (pthread_mutex_init(&st->lock, NULL) != 0) {
        mem_deref(st);
        return ENOMEM;
    }
    st->lock_ready = true;

    if (arg) {
        st->video = *(struct video **)arg;
        if (st->video)
            video_call_id_refresh(st->video, st->id);
    }

    *vsp = st;
    return 0;
}

static int android_vidisp_update(struct vidisp_st *st, bool fullscreen,
                                 int orient, const struct vidrect *window)
{
    (void)st;
    (void)fullscreen;
    (void)orient;
    (void)window;
    return 0;
}

static int android_vidisp_disp(struct vidisp_st *st, const char *title,
                               const struct vidframe *frame,
                               uint64_t timestamp)
{
    ANativeWindow *win;

    (void)title;
    (void)timestamp;
    if (!st || !frame || !vidframe_isvalid(frame))
        return 0;

    pthread_mutex_lock(&st->lock);
    if (!st->id[0] && st->video)
        video_call_id_refresh(st->video, st->id);

    win = st->id[0] ? ts_android_window_get(st->id, TS_SURFACE_DISPLAY)
                    : NULL;
    if (!win) {
        if (st->renderer.win)
            renderer_reset_egl(&st->renderer);
        pthread_mutex_unlock(&st->lock);
        return 0;
    }

    renderer_render(&st->renderer, win, (int)frame->size.w,
                    (int)frame->size.h, frame);
    ANativeWindow_release(win);
    pthread_mutex_unlock(&st->lock);
    return 0;
}

static void android_vidisp_hide(struct vidisp_st *st)
{
    if (!st || !st->lock_ready)
        return;
    pthread_mutex_lock(&st->lock);
    renderer_reset_egl(&st->renderer);
    pthread_mutex_unlock(&st->lock);
}

/* ------------------------------------------------------------------------- */
/* Android camera module (vidsrc, Camera2 NDK)                               */
/* ------------------------------------------------------------------------- */

struct vidsrc_st {
    pthread_t thread;
    bool thread_started;
    atomic_bool stop;
    struct vidsz req_size;
    double req_fps;
    vidsrc_frame_h *frameh;
    void *arg;
    struct video *video;
    char id[TS_VIDEO_ID_MAX];
    struct vidframe *frame;
    struct vidframe *rotated;
    int rotation;
    atomic_int wake_fd;
    atomic_bool frame_pending;

    /* Worker thread only. */
    struct ts_renderer renderer;
    ACameraManager *manager;
    ACameraDevice *device;
    ACameraCaptureSession *session;
    ACaptureRequest *request;
    AImageReader *reader;
    ACaptureSessionOutputContainer *container;
    ACaptureSessionOutput *output;
    ACameraOutputTarget *target;
    ACameraDevice_StateCallbacks device_cb;
    ACameraCaptureSession_stateCallbacks session_cb;
    AImageReader_ImageListener image_cb;
    bool disconnected;
};

static void camera_cleanup(struct vidsrc_st *st)
{
    if (st->session) {
        ACameraCaptureSession_stopRepeating(st->session);
        ACameraCaptureSession_close(st->session);
        st->session = NULL;
    }
    if (st->request) {
        ACaptureRequest_free(st->request);
        st->request = NULL;
    }
    if (st->target) {
        ACameraOutputTarget_free(st->target);
        st->target = NULL;
    }
    if (st->device) {
        ACameraDevice_close(st->device);
        st->device = NULL;
    }
    if (st->container) {
        ACaptureSessionOutputContainer_free(st->container);
        st->container = NULL;
    }
    if (st->output) {
        ACaptureSessionOutput_free(st->output);
        st->output = NULL;
    }
    if (st->reader) {
        AImageReader_setImageListener(st->reader, NULL);
        AImageReader_delete(st->reader);
        st->reader = NULL;
    }
    st->disconnected = false;
}

static void on_device_disconnected(void *context, ACameraDevice *device)
{
    struct vidsrc_st *st = context;

    (void)device;
    if (st)
        st->disconnected = true;
}

static void on_device_error(void *context, ACameraDevice *device, int error)
{
    struct vidsrc_st *st = context;

    (void)device;
    LOGW("camera device error: %d", error);
    if (st)
        st->disconnected = true;
}

static void on_session_closed(void *context, ACameraCaptureSession *session)
{
    (void)context;
    (void)session;
}

static void on_session_ready(void *context, ACameraCaptureSession *session)
{
    (void)context;
    (void)session;
}

static void on_session_active(void *context, ACameraCaptureSession *session)
{
    (void)context;
    (void)session;
}

static void rotate_plane(const uint8_t *src, int sw, int sh, int ss,
                         uint8_t *dst, int ds, int deg)
{
    if (deg == 90) {
        for (int y = 0; y < sw; y++)
            for (int x = 0; x < sh; x++)
                dst[y * ds + x] = src[(sh - 1 - x) * ss + y];
    }
    else if (deg == 270) {
        for (int y = 0; y < sw; y++)
            for (int x = 0; x < sh; x++)
                dst[y * ds + x] = src[x * ss + (sw - 1 - y)];
    }
    else {
        for (int y = 0; y < sh; y++)
            for (int x = 0; x < sw; x++)
                dst[y * ds + x] = src[(sh - 1 - y) * ss + (sw - 1 - x)];
    }
}

static int rotate_frame_yuv420(struct vidframe **srcp, struct vidframe **dstp,
                               int deg)
{
    struct vidframe *src = *srcp;
    int sw, sh, dw, dh;

    if (!src || !src->data[0] || !dstp || src->fmt != VID_FMT_YUV420P)
        return EINVAL;
    sw = (int)src->size.w;
    sh = (int)src->size.h;
    if (sw <= 0 || sh <= 0 || (sw & 1) || (sh & 1))
        return EINVAL;
    dw = deg == 180 ? sw : sh;
    dh = deg == 180 ? sh : sw;

    struct vidframe *dst = *dstp;
    if (!dst || (int)dst->size.w != dw || (int)dst->size.h != dh ||
        dst->fmt != VID_FMT_YUV420P) {
        struct vidsz sz = { (unsigned)dw, (unsigned)dh };
        if (dst) dst = mem_deref(dst);
        int err = vidframe_alloc(&dst, VID_FMT_YUV420P, &sz);
        if (err) return err;
        *dstp = dst;
    }
    rotate_plane(src->data[0], sw, sh, src->linesize[0],
                 dst->data[0], dst->linesize[0], deg);
    rotate_plane(src->data[1], sw / 2, sh / 2, src->linesize[1],
                 dst->data[1], dst->linesize[1], deg);
    rotate_plane(src->data[2], sw / 2, sh / 2, src->linesize[2],
                 dst->data[2], dst->linesize[2], deg);
    return 0;
}

static void process_image(struct vidsrc_st *st, AImage *image)
{
    int32_t cw = 0, ch = 0, planes = 0;
    uint8_t *p[3] = { NULL, NULL, NULL };
    int32_t rs[3] = { 0, 0, 0 };
    int32_t ps[3] = { 0, 0, 0 };
    int len[3] = { 0, 0, 0 };
    int rw, rh;
    int dyl, dul, dvl;
    uint8_t *dy0, *du0, *dv0;
    int cw_i, ch_i;
    int half_w, scw, sch;
    ANativeWindow *pwin;
    char id[TS_VIDEO_ID_MAX];

    if (!st || !image || !st->frame)
        return;
    if (AImage_getWidth(image, &cw) != AMEDIA_OK ||
        AImage_getHeight(image, &ch) != AMEDIA_OK ||
        AImage_getNumberOfPlanes(image, &planes) != AMEDIA_OK)
        return;
    if (cw <= 0 || ch <= 0 || planes < 3)
        return;

    for (int i = 0; i < 3; i++) {
        if (AImage_getPlaneData(image, i, &p[i], &len[i]) != AMEDIA_OK ||
            AImage_getPlaneRowStride(image, i, &rs[i]) != AMEDIA_OK ||
            AImage_getPlanePixelStride(image, i, &ps[i]) != AMEDIA_OK)
            return;
        if (!p[i] || rs[i] <= 0 || ps[i] <= 0)
            return;
    }

    rw = (int)st->req_size.w;
    rh = (int)st->req_size.h;
    cw_i = (int)cw;
    ch_i = (int)ch;
    dy0 = st->frame->data[0];
    du0 = st->frame->data[1];
    dv0 = st->frame->data[2];
    if (!dy0 || !du0 || !dv0)
        return;
    dyl = (int)st->frame->linesize[0];
    dul = (int)st->frame->linesize[1];
    dvl = (int)st->frame->linesize[2];
    half_w = rw / 2;
    scw = cw_i / 2;
    sch = ch_i / 2;
    if (scw < 1)
        scw = 1;
    if (sch < 1)
        sch = 1;

    for (int y = 0; y < rh; y++) {
        int sy = (int)(((int64_t)y * ch_i) / rh);
        const uint8_t *yrow;
        uint8_t *dy;

        if (sy >= ch_i)
            sy = ch_i - 1;
        yrow = p[0] + (size_t)sy * (size_t)rs[0];
        dy = dy0 + (size_t)y * (size_t)dyl;
        for (int x = 0; x < rw; x++) {
            int sx = (int)(((int64_t)x * cw_i) / rw);
            if (sx >= cw_i)
                sx = cw_i - 1;
            dy[x] = yrow[sx * ps[0]];
        }

        if ((y & 1) == 0 && half_w > 0) {
            int cy = sy / 2;
            const uint8_t *urow;
            const uint8_t *vrow;
            uint8_t *du;
            uint8_t *dv;

            if (cy >= sch)
                cy = sch - 1;
            urow = p[1] + (size_t)cy * (size_t)rs[1];
            vrow = p[2] + (size_t)cy * (size_t)rs[2];
            du = du0 + (size_t)(y / 2) * (size_t)dul;
            dv = dv0 + (size_t)(y / 2) * (size_t)dvl;
            for (int cx = 0; cx < half_w; cx++) {
                int scx = (int)(((int64_t)cx * scw) / half_w);
                if (scx >= scw)
                    scx = scw - 1;
                du[cx] = urow[scx * ps[1]];
                dv[cx] = vrow[scx * ps[2]];
            }
        }
    }

    struct vidframe *out = st->frame;
    if ((st->rotation == 90 || st->rotation == 180 || st->rotation == 270) &&
        rotate_frame_yuv420(&st->frame, &st->rotated, st->rotation) == 0)
        out = st->rotated;

    if (st->frameh)
        st->frameh(out, tmr_jiffies_usec(), st->arg);

    id[0] = '\0';
    if (st->id[0])
        id_copy(id, st->id);
    else if (st->video)
        video_call_id_refresh(st->video, id);

    pwin = id[0] ? ts_android_window_get(id, TS_SURFACE_PREVIEW) : NULL;
    if (pwin) {
        renderer_render(&st->renderer, pwin, out->size.w, out->size.h, out);
        ANativeWindow_release(pwin);
    }
    else if (st->renderer.win)
        renderer_reset_egl(&st->renderer);
}

static void on_image_available(void *context, AImageReader *reader)
{
    struct vidsrc_st *st = context;
    int fd;

    (void)reader;
    if (!st || atomic_load(&st->stop))
        return;
    atomic_store(&st->frame_pending, true);
    fd = atomic_load(&st->wake_fd);
    if (fd >= 0) {
        uint64_t one = 1;
        ssize_t n = write(fd, &one, sizeof(one));
        (void)n;
    }
}

static int on_wake_fd(int fd, int events, void *data)
{
    uint64_t v;

    (void)events;
    (void)data;
    while (read(fd, &v, sizeof(v)) > 0) {
    }
    return 1;
}

static void process_pending_image(struct vidsrc_st *st)
{
    AImage *image = NULL;

    if (!st->reader)
        return;
    if (AImageReader_acquireLatestImage(st->reader, &image) != AMEDIA_OK ||
        !image)
        return;
    process_image(st, image);
    AImage_delete(image);
}

static int camera_choose_size(ACameraMetadata *chars, int *out_w, int *out_h)
{
    ACameraMetadata_const_entry e;
    uint32_t n;
    long best = LONG_MAX;
    int best_w = 640, best_h = 360;

    memset(&e, 0, sizeof(e));
    if (ACameraMetadata_getConstEntry(
            chars, ACAMERA_SCALER_AVAILABLE_STREAM_CONFIGURATIONS, &e) !=
            ACAMERA_OK ||
        e.type != ACAMERA_TYPE_INT32 || !e.data.i32 || e.count < 4)
        return 0;

    n = e.count / 4u;
    for (uint32_t i = 0; i < n; i++) {
        const int32_t *c = e.data.i32 + (size_t)i * 4u;
        int w, h;
        long dist, score;

        if (c[2] != AIMAGE_FORMAT_YUV_420_888 || c[3] != 0)
            continue;
        w = (int)c[0];
        h = (int)c[1];
        if (w <= 0 || h <= 0)
            continue;
        dist = labs((long)w - 640L) + labs((long)h - 360L);
        if ((long)w * 9L == (long)h * 16L) {
            score = dist;
        } else {
            long aspect = labs((long)w * 9L - (long)h * 16L);
            score = 1000000L + dist * 10L + aspect / 10L;
        }
        if (score < best) {
            best = score;
            best_w = w;
            best_h = h;
        }
    }
    *out_w = best_w;
    *out_h = best_h;
    return 0;
}

static void camera_choose_fps(ACameraMetadata *chars, double req_fps,
                              int32_t out_range[2])
{
    ACameraMetadata_const_entry e;
    uint32_t n;
    int req = (int)(req_fps + 0.5);
    long best = LONG_MAX;
    int32_t best_lo = 15, best_hi = 15;

    if (req < 1)
        req = 15;
    memset(&e, 0, sizeof(e));
    if (ACameraMetadata_getConstEntry(
            chars, ACAMERA_CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES, &e) ==
            ACAMERA_OK &&
        e.type == ACAMERA_TYPE_INT32 && e.data.i32 && e.count >= 2) {
        n = e.count / 2u;
        for (uint32_t i = 0; i < n; i++) {
            int lo = (int)e.data.i32[i * 2u];
            int hi = (int)e.data.i32[i * 2u + 1u];
            long score;

            if (lo > hi) {
                int t = lo;
                lo = hi;
                hi = t;
            }
            if (lo <= req && req <= hi)
                score = (long)(hi - lo);
            else if (lo > req)
                score = 1000L + (long)(lo - req) * 10L;
            else
                score = 1000L + (long)(req - hi) * 10L;
            if (score < best) {
                best = score;
                best_lo = lo;
                best_hi = hi;
            }
        }
    }
    out_range[0] = best_lo;
    out_range[1] = best_hi;
}

static int camera_open(struct vidsrc_st *st)
{
    ACameraIdList *ids = NULL;
    char cam_id[TS_VIDEO_ID_MAX];
    bool have_cam = false;
    ACameraMetadata *chars = NULL;
    int cap_w = 640, cap_h = 360;
    int32_t fps_range[2] = { 15, 15 };
    ANativeWindow *reader_win = NULL;
    ACaptureRequest *reqs[1];
    camera_status_t status;

    if (!st->manager) {
        st->manager = ACameraManager_create();
        if (!st->manager)
            return ENODEV;
    }

    if (ACameraManager_getCameraIdList(st->manager, &ids) != ACAMERA_OK ||
        !ids || ids->numCameras <= 0) {
        if (ids)
            ACameraManager_deleteCameraIdList(ids);
        return ENODEV;
    }

    cam_id[0] = '\0';
    for (int i = 0; i < ids->numCameras; i++) {
        const char *id = ids->cameraIds ? ids->cameraIds[i] : NULL;
        ACameraMetadata *c = NULL;

        if (!id)
            continue;
        if (!have_cam) {
            id_copy(cam_id, id);
            have_cam = true;
        }
        if (ACameraManager_getCameraCharacteristics(st->manager, id, &c) ==
                ACAMERA_OK &&
            c) {
            ACameraMetadata_const_entry e;
            bool back = false;

            memset(&e, 0, sizeof(e));
            if (ACameraMetadata_getConstEntry(c, ACAMERA_LENS_FACING, &e) ==
                    ACAMERA_OK &&
                e.type == ACAMERA_TYPE_BYTE && e.data.u8 && e.count >= 1 &&
                e.data.u8[0] == ACAMERA_LENS_FACING_BACK)
                back = true;
            ACameraMetadata_free(c);
            if (back) {
                id_copy(cam_id, id);
                break;
            }
        }
    }
    ACameraManager_deleteCameraIdList(ids);
    if (!have_cam)
        return ENODEV;

    if (ACameraManager_getCameraCharacteristics(st->manager, cam_id,
                                                &chars) == ACAMERA_OK &&
        chars) {
        camera_choose_size(chars, &cap_w, &cap_h);
        camera_choose_fps(chars, st->req_fps, fps_range);
        ACameraMetadata_const_entry ori;
        memset(&ori, 0, sizeof(ori));
        if (ACameraMetadata_getConstEntry(chars,
                ACAMERA_SENSOR_ORIENTATION, &ori) == ACAMERA_OK &&
            ori.type == ACAMERA_TYPE_INT32 && ori.data.i32 && ori.count >= 1) {
            st->rotation = ((ori.data.i32[0] % 360) + 360) % 360;
            if (st->rotation != 90 && st->rotation != 180 &&
                st->rotation != 270)
                st->rotation = 0;
        }
        ACameraMetadata_free(chars);
        chars = NULL;
    }

    if (AImageReader_new(cap_w, cap_h, AIMAGE_FORMAT_YUV_420_888, 2,
                         &st->reader) != AMEDIA_OK ||
        !st->reader)
        goto fail;
    memset(&st->image_cb, 0, sizeof(st->image_cb));
    st->image_cb.context = st;
    st->image_cb.onImageAvailable = on_image_available;
    AImageReader_setImageListener(st->reader, &st->image_cb);
    if (AImageReader_getWindow(st->reader, &reader_win) != AMEDIA_OK ||
        !reader_win)
        goto fail;

    if (ACaptureSessionOutput_create(reader_win, &st->output) != ACAMERA_OK ||
        !st->output)
        goto fail;
    if (ACaptureSessionOutputContainer_create(&st->container) != ACAMERA_OK ||
        !st->container)
        goto fail;
    if (ACaptureSessionOutputContainer_add(st->container, st->output) !=
        ACAMERA_OK)
        goto fail;

    memset(&st->device_cb, 0, sizeof(st->device_cb));
    st->device_cb.context = st;
    st->device_cb.onDisconnected = on_device_disconnected;
    st->device_cb.onError = on_device_error;
    if (ACameraManager_openCamera(st->manager, cam_id, &st->device_cb,
                                  &st->device) != ACAMERA_OK ||
        !st->device)
        goto fail;

    memset(&st->session_cb, 0, sizeof(st->session_cb));
    st->session_cb.context = st;
    st->session_cb.onClosed = on_session_closed;
    st->session_cb.onReady = on_session_ready;
    st->session_cb.onActive = on_session_active;
    if (ACameraDevice_createCaptureSession(st->device, st->container,
                                           &st->session_cb,
                                           &st->session) != ACAMERA_OK ||
        !st->session)
        goto fail;

    if (ACameraDevice_createCaptureRequest(st->device, TEMPLATE_PREVIEW,
                                           &st->request) != ACAMERA_OK ||
        !st->request)
        goto fail;
    if (ACameraOutputTarget_create(reader_win, &st->target) != ACAMERA_OK ||
        !st->target)
        goto fail;
    if (ACaptureRequest_addTarget(st->request, st->target) != ACAMERA_OK)
        goto fail;

    status = ACaptureRequest_setEntry_i32(
        st->request, ACAMERA_CONTROL_AE_TARGET_FPS_RANGE, 2, fps_range);
    if (status != ACAMERA_OK)
        LOGW("set target fps range failed: %d", (int)status);

    reqs[0] = st->request;
    status = ACameraCaptureSession_setRepeatingRequest(
        st->session, NULL, 1, reqs, NULL);
    if (status != ACAMERA_OK) {
        LOGW("setRepeatingRequest failed: %d", (int)status);
        goto fail;
    }

    LOGI("camera started: id=%s capture=%dx%d target=%dx%d fps=%d-%d",
         cam_id, cap_w, cap_h, (int)st->req_size.w, (int)st->req_size.h,
         (int)fps_range[0], (int)fps_range[1]);
    return 0;

fail:
    camera_cleanup(st);
    return ENODEV;
}

static void camera_wait_ms(struct vidsrc_st *st, int ms)
{
    for (int waited = 0; waited < ms && !atomic_load(&st->stop);
         waited += 100)
        ALooper_pollOnce(100, NULL, NULL, NULL);
}

static void *camera_thread(void *arg)
{
    struct vidsrc_st *st = arg;
    ALooper *looper = ALooper_prepare(ALOOPER_PREPARE_ALLOW_NON_CALLBACKS);
    int efd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    int poll_ms = 100;

    if (efd >= 0) {
        if (looper &&
            ALooper_addFd(looper, efd, 0, ALOOPER_EVENT_INPUT, on_wake_fd,
                          st) < 0) {
            close(efd);
            efd = -1;
        }
    }
    atomic_store(&st->wake_fd, efd);
    if (efd < 0)
        poll_ms = 10;

    while (!atomic_load(&st->stop)) {
        if (!st->device) {
            if (camera_open(st) != 0) {
                camera_wait_ms(st, 1000);
                continue;
            }
        }

        ALooper_pollOnce(poll_ms, NULL, NULL, NULL);
        if (atomic_exchange(&st->frame_pending, false))
            process_pending_image(st);
        if (st->disconnected) {
            camera_cleanup(st);
            camera_wait_ms(st, 500);
        }
    }

    camera_cleanup(st);
    if (st->manager) {
        ACameraManager_delete(st->manager);
        st->manager = NULL;
    }
    renderer_free(&st->renderer);
    if (looper && efd >= 0)
        ALooper_removeFd(looper, efd);
    atomic_store(&st->wake_fd, -1);
    if (efd >= 0)
        close(efd);
    return NULL;
}

static void vidsrc_destructor(void *arg)
{
    struct vidsrc_st *st = arg;

    if (!st)
        return;
    atomic_store(&st->stop, true);
    if (st->thread_started) {
        pthread_join(st->thread, NULL);
        st->thread_started = false;
    }
    if (st->frame) {
        st->frame = mem_deref(st->frame);
    }
    if (st->rotated) {
        st->rotated = mem_deref(st->rotated);
    }
    renderer_free(&st->renderer);
}

static int android_vidsrc_alloc(struct vidsrc_st **vsp,
                                const struct vidsrc *vs,
                                struct vidsrc_prm *prm,
                                const struct vidsz *size, const char *fmt,
                                const char *dev, vidsrc_frame_h *frameh,
                                vidsrc_packet_h *packeth,
                                vidsrc_error_h *errorh, void *arg)
{
    struct vidsrc_st *st;
    unsigned w = 640, h = 360;
    double fps = 15.0;
    int err;

    (void)vs;
    (void)fmt;
    (void)dev;
    (void)packeth;
    (void)errorh;
    if (!vsp)
        return EINVAL;

    st = mem_zalloc(sizeof(*st), vidsrc_destructor);
    if (!st)
        return ENOMEM;

    atomic_init(&st->stop, false);
    atomic_init(&st->wake_fd, -1);
    atomic_init(&st->frame_pending, false);
    memset(&st->renderer, 0, sizeof(st->renderer));
    st->renderer.dpy = EGL_NO_DISPLAY;
    st->renderer.ctx = EGL_NO_CONTEXT;
    st->renderer.surf = EGL_NO_SURFACE;
    st->renderer.u_tex = -1;

    if (arg) {
        st->video = *(struct video **)arg;
        if (st->video)
            video_call_id_refresh(st->video, st->id);
    }
    st->frameh = frameh;
    st->arg = arg;

    if (size && size->w > 0 && size->h > 0) {
        w = size->w;
        h = size->h;
    }
    if (w < 2)
        w = 2;
    if (h < 2)
        h = 2;
    if (w > 4096)
        w = 4096;
    if (h > 4096)
        h = 4096;
    w &= ~1u;
    h &= ~1u;
    st->req_size.w = w;
    st->req_size.h = h;

    if (prm && prm->fps >= 1.0 && prm->fps <= 60.0)
        fps = prm->fps;
    st->req_fps = fps;

    err = vidframe_alloc(&st->frame, VID_FMT_YUV420P, &st->req_size);
    if (err || !st->frame) {
        mem_deref(st);
        return err ? err : ENOMEM;
    }

    if (pthread_create(&st->thread, NULL, camera_thread, st) == 0) {
        st->thread_started = true;
    } else {
        LOGE("failed to start camera thread");
    }

    *vsp = st;
    return 0;
}

static void android_vidsrc_update(struct vidsrc_st *st,
                                  struct vidsrc_prm *prm, const char *dev)
{
    (void)st;
    (void)prm;
    (void)dev;
}

/* ------------------------------------------------------------------------- */
/* Module registration                                                       */
/* ------------------------------------------------------------------------- */

static struct vidisp *g_vidisp;
static struct vidsrc *g_vidsrc;
static bool g_registered;

int ts_android_video_register(void)
{
    int err;

    if (g_registered)
        return 0;

    err = vidisp_register(&g_vidisp, baresip_vidispl(), "android",
                          android_vidisp_alloc, android_vidisp_update,
                          android_vidisp_disp, android_vidisp_hide);
    if (err)
        return err;

    err = vidsrc_register(&g_vidsrc, baresip_vidsrcl(), "android",
                          android_vidsrc_alloc, android_vidsrc_update);
    if (err) {
        g_vidisp = mem_deref(g_vidisp);
        return err;
    }

    g_registered = true;
    return 0;
}

void ts_android_video_unregister(void)
{
    if (!g_registered)
        return;

    g_vidsrc = mem_deref(g_vidsrc);
    g_vidisp = mem_deref(g_vidisp);
    g_registered = false;

    windows_clear_all();
    ts_surface_store_clear();
}
