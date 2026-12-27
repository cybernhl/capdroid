// What libEGL.so does on Android with windows, which ANGLE on macOS can only do with layers of Cocoa. A window surface is a
// pbuffer here; eglSwapBuffers reads the finished picture and puts it into the Android window, which the processor draws into.
// angle.py gives all the other names of EGL to ANGLE's own entry points.
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>

#include <android/native_window.h>
#include <system/window.h>

#include <dlfcn.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <cstdint>
#include <cstring>
#include <map>
#include <mutex>
#include <set>
#include <vector>

extern "C" {
EGLBoolean EGL_QuerySurface(EGLDisplay, EGLSurface, EGLint, EGLint*);
EGLBoolean EGL_MakeCurrent(EGLDisplay, EGLSurface, EGLSurface, EGLContext);
EGLBoolean EGL_DestroySurface(EGLDisplay, EGLSurface);
EGLBoolean EGL_SwapBuffers(EGLDisplay, EGLSurface);
EGLBoolean EGL_SwapInterval(EGLDisplay, EGLint);
EGLBoolean EGL_SurfaceAttrib(EGLDisplay, EGLSurface, EGLint, EGLint);
EGLSurface EGL_GetCurrentSurface(EGLint);
EGLBoolean EGL_Initialize(EGLDisplay, EGLint*, EGLint*);
EGLBoolean EGL_Terminate(EGLDisplay);
EGLBoolean EGL_GetConfigAttrib(EGLDisplay, EGLConfig, EGLint, EGLint*);
__eglMustCastToProperFunctionPointerType EGL_GetProcAddress(const char*);
}

namespace {

struct Window {
    ANativeWindow* window;
    EGLDisplay display;
    EGLConfig config;
    EGLSurface buffer;  // the pbuffer that is drawn into
    int width, height;
    int interval = 1;
    int64_t shown = 0;
    std::vector<uint8_t> pixels;
};

std::mutex lock;
std::set<Window*> windows;
std::map<EGLDisplay, int> initialized;
thread_local EGLSurface current[2];  // what the app made current: the handles that it knows

Window* find(EGLSurface surface) {
    std::lock_guard held(lock);
    auto at = windows.find(static_cast<Window*>(surface));
    return at == windows.end() ? nullptr : *at;
}

EGLSurface real(EGLSurface surface) {
    Window* w = find(surface);
    return w ? w->buffer : surface;
}

int ask(ANativeWindow* window, int what) {
    int value = 0;
    window->query(window, what, &value);
    return value;
}

EGLSurface pbuffer(EGLDisplay display, EGLConfig config, int width, int height) {
    const EGLint size[] = {EGL_WIDTH, width, EGL_HEIGHT, height, EGL_NONE};
    return eglCreatePbufferSurface(display, config, size);
}

int64_t now() { return clock_gettime_nsec_np(CLOCK_UPTIME_RAW); }

// After the window has changed its size, the next frame is drawn in the new one
void follow(Window* w) {
    const int width = std::max(ask(w->window, NATIVE_WINDOW_WIDTH), 1), height = std::max(ask(w->window, NATIVE_WINDOW_HEIGHT), 1);
    if (width == w->width && height == w->height) return;
    EGLSurface made = pbuffer(w->display, w->config, width, height);
    if (made == EGL_NO_SURFACE) return;
    EGLSurface old = w->buffer;
    w->buffer = made;
    w->width = width;
    w->height = height;
    const EGLContext context = eglGetCurrentContext();
    const EGLSurface draw = static_cast<EGLSurface>(w);
    if (context != EGL_NO_CONTEXT && (current[0] == draw || current[1] == draw)) {
        EGL_MakeCurrent(w->display, real(current[0]), real(current[1]), context);
    }
    EGL_DestroySurface(w->display, old);
}

// Reads the frame without disturbing what the app has bound
void read(Window* w) {
    EGLint version = 2;
    eglQueryContext(w->display, eglGetCurrentContext(), EGL_CONTEXT_CLIENT_VERSION, &version);
    const GLenum target = version >= 3 ? GL_READ_FRAMEBUFFER : GL_FRAMEBUFFER;
    GLint framebuffer = 0, buffer = 0, alignment = 4, row = 0, rows = 0, left = 0;
    glGetIntegerv(version >= 3 ? GL_READ_FRAMEBUFFER_BINDING : GL_FRAMEBUFFER_BINDING, &framebuffer);
    glGetIntegerv(GL_PACK_ALIGNMENT, &alignment);
    if (version >= 3) {
        glGetIntegerv(GL_PIXEL_PACK_BUFFER_BINDING, &buffer);
        glGetIntegerv(GL_PACK_ROW_LENGTH, &row);
        glGetIntegerv(GL_PACK_SKIP_ROWS, &rows);
        glGetIntegerv(GL_PACK_SKIP_PIXELS, &left);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
        glPixelStorei(GL_PACK_ROW_LENGTH, 0);
        glPixelStorei(GL_PACK_SKIP_ROWS, 0);
        glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
    }
    glBindFramebuffer(target, 0);
    glPixelStorei(GL_PACK_ALIGNMENT, 4);
    w->pixels.resize(size_t(w->width) * w->height * 4);
    glReadPixels(0, 0, w->width, w->height, GL_RGBA, GL_UNSIGNED_BYTE, w->pixels.data());
    glBindFramebuffer(target, framebuffer);
    glPixelStorei(GL_PACK_ALIGNMENT, alignment);
    if (version >= 3) {
        glBindBuffer(GL_PIXEL_PACK_BUFFER, buffer);
        glPixelStorei(GL_PACK_ROW_LENGTH, row);
        glPixelStorei(GL_PACK_SKIP_ROWS, rows);
        glPixelStorei(GL_PACK_SKIP_PIXELS, left);
    }
}

bool post(Window* w) {
    ANativeWindow_Buffer out;
    ARect all = {0, 0, w->width, w->height};
    if (w->window->perform(w->window, NATIVE_WINDOW_LOCK, &out, &all) != 0) return false;
    const bool narrow = out.format == 4;  // RGB_565
    const int width = std::min(w->width, out.width), height = std::min(w->height, out.height);
    for (int y = 0; y < height; y++) {
        // OpenGL's first row is the lowest one
        const uint8_t* from = w->pixels.data() + size_t(w->height - 1 - y) * w->width * 4;
        if (narrow) {
            uint16_t* to = static_cast<uint16_t*>(out.bits) + size_t(y) * out.stride;
            for (int x = 0; x < width; x++) to[x] = uint16_t((from[4 * x] >> 3) << 11 | (from[4 * x + 1] >> 2) << 5 | from[4 * x + 2] >> 3);
        } else {
            memcpy(static_cast<uint8_t*>(out.bits) + size_t(y) * out.stride * 4, from, size_t(width) * 4);
        }
    }
    return w->window->perform(w->window, NATIVE_WINDOW_UNLOCK_AND_POST) == 0;
}

EGLSurface create(EGLDisplay display, EGLConfig config, ANativeWindow* window) {
    if (window == nullptr || window->common.magic != ANDROID_NATIVE_WINDOW_MAGIC) {
        EGL_SwapBuffers(display, EGL_NO_SURFACE);  // EGL_BAD_SURFACE: what is not a window of Android's gets no surface
        return EGL_NO_SURFACE;
    }
    const int width = std::max(ask(window, NATIVE_WINDOW_WIDTH), 1), height = std::max(ask(window, NATIVE_WINDOW_HEIGHT), 1);
    EGLSurface buffer = pbuffer(display, config, width, height);
    if (buffer == EGL_NO_SURFACE) return EGL_NO_SURFACE;
    window->common.incRef(&window->common);
    Window* w = new Window{window, display, config, buffer, width, height};
    std::lock_guard held(lock);
    windows.insert(w);
    return static_cast<EGLSurface>(w);
}

}  // namespace

extern "C" {

// Android counts how often a display was initialized, and ends it with the last eglTerminate: every GLSurfaceView has a thread
// that does both, and all share the one display
EGLBoolean EGLAPIENTRY eglInitialize(EGLDisplay display, EGLint* major, EGLint* minor) {
    if (!EGL_Initialize(display, major, minor)) return EGL_FALSE;
    std::lock_guard held(lock);
    initialized[display]++;
    return EGL_TRUE;
}

EGLBoolean EGLAPIENTRY eglTerminate(EGLDisplay display) {
    {
        std::lock_guard held(lock);
        if (initialized[display] > 0 && --initialized[display] > 0) return EGL_TRUE;
    }
    return EGL_Terminate(display);
}

EGLSurface EGLAPIENTRY eglCreateWindowSurface(EGLDisplay display, EGLConfig config, EGLNativeWindowType window, const EGLint*) {
    return create(display, config, reinterpret_cast<ANativeWindow*>(window));
}

EGLSurface EGLAPIENTRY eglCreatePlatformWindowSurface(EGLDisplay display, EGLConfig config, void* window, const EGLAttrib*) {
    return create(display, config, static_cast<ANativeWindow*>(window));
}

EGLSurface EGLAPIENTRY eglCreatePlatformWindowSurfaceEXT(EGLDisplay display, EGLConfig config, void* window, const EGLint*) {
    return create(display, config, static_cast<ANativeWindow*>(window));
}

EGLBoolean EGLAPIENTRY eglDestroySurface(EGLDisplay display, EGLSurface surface) {
    Window* w = find(surface);
    if (!w) return EGL_DestroySurface(display, surface);
    {
        std::lock_guard held(lock);
        windows.erase(w);
    }
    const EGLBoolean done = EGL_DestroySurface(display, w->buffer);
    w->window->common.decRef(&w->window->common);
    delete w;
    return done;
}

EGLBoolean EGLAPIENTRY eglMakeCurrent(EGLDisplay display, EGLSurface draw, EGLSurface read_, EGLContext context) {
    if (!EGL_MakeCurrent(display, real(draw), real(read_), context)) return EGL_FALSE;
    current[0] = draw;
    current[1] = read_;
    return EGL_TRUE;
}

EGLSurface EGLAPIENTRY eglGetCurrentSurface(EGLint which) {
    const EGLSurface surface = current[which == EGL_READ];
    return find(surface) ? surface : EGL_GetCurrentSurface(which);
}

EGLBoolean EGLAPIENTRY eglSwapBuffers(EGLDisplay display, EGLSurface surface) {
    Window* w = find(surface);
    if (!w) return EGL_SwapBuffers(display, surface);
    if (eglGetCurrentContext() == EGL_NO_CONTEXT || current[0] != surface) {
        return EGL_SwapBuffers(display, EGL_NO_SURFACE);  // fails, and says why
    }
    read(w);
    if (w->interval > 0) {
        const int64_t wait = w->shown + w->interval * int64_t(1000000000 / 60) - now();
        if (wait > 0) usleep(useconds_t(wait / 1000));
    }
    w->shown = now();
    if (!post(w)) return EGL_SwapBuffers(display, EGL_NO_SURFACE);
    follow(w);
    return EGL_TRUE;
}

EGLBoolean EGLAPIENTRY eglSwapBuffersWithDamageKHR(EGLDisplay display, EGLSurface surface, const EGLint*, EGLint) {
    return eglSwapBuffers(display, surface);
}

EGLBoolean EGLAPIENTRY eglSwapBuffersWithDamageEXT(EGLDisplay display, EGLSurface surface, const EGLint*, EGLint) {
    return eglSwapBuffers(display, surface);
}

EGLBoolean EGLAPIENTRY eglSwapInterval(EGLDisplay display, EGLint interval) {
    if (Window* w = find(current[0])) w->interval = std::clamp(interval, 0, 4);
    return EGL_SwapInterval(display, interval);
}

EGLBoolean EGLAPIENTRY eglQuerySurface(EGLDisplay display, EGLSurface surface, EGLint what, EGLint* value) {
    Window* w = find(surface);
    if (!w) return EGL_QuerySurface(display, surface, what, value);
    if (what == EGL_WIDTH) return *value = w->width, EGL_TRUE;
    if (what == EGL_HEIGHT) return *value = w->height, EGL_TRUE;
    return EGL_QuerySurface(display, w->buffer, what, value);
}

EGLBoolean EGLAPIENTRY eglSurfaceAttrib(EGLDisplay display, EGLSurface surface, EGLint what, EGLint value) {
    return EGL_SurfaceAttrib(display, real(surface), what, value);
}

EGLBoolean EGLAPIENTRY eglGetConfigAttrib(EGLDisplay display, EGLConfig config, EGLint what, EGLint* value) {
    const EGLBoolean done = EGL_GetConfigAttrib(display, config, what, value);
    // the format that an app gives its window: RGBA_8888
    if (done && what == EGL_NATIVE_VISUAL_ID) *value = 1;
    return done;
}

// Frames are shown as they come: when an app wants one shown is not looked at
EGLBoolean EGLAPIENTRY eglPresentationTimeANDROID(EGLDisplay, EGLSurface, EGLnsecsANDROID) { return EGL_TRUE; }

// The library's own names first: ANGLE's table would give its entry points for windows, past what is done here
__eglMustCastToProperFunctionPointerType EGLAPIENTRY eglGetProcAddress(const char* name) {
    if (name != nullptr && (strncmp(name, "egl", 3) == 0 || strncmp(name, "gl", 2) == 0)) {
        Dl_info found, own;
        void* at = dlsym(RTLD_SELF, name);
        if (at && dladdr(at, &found) && dladdr(reinterpret_cast<void*>(&eglGetProcAddress), &own) && found.dli_fbase == own.dli_fbase) {
            return reinterpret_cast<__eglMustCastToProperFunctionPointerType>(at);
        }
    }
    return EGL_GetProcAddress(name);
}

}  // extern "C"
