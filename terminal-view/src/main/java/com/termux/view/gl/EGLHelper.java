package com.termux.view.gl;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.view.Surface;

/**
 * Thin wrapper around EGL14 that creates an OpenGL ES 2.0 context bound to a
 * {@link Surface} (a {@code SurfaceView}'s Surface, or a {@code TextureView}'s SurfaceTexture).
 *
 * <p>All GL calls for the terminal must run on the thread that owns this context
 * (after {@link #makeCurrent()}).
 */
public final class EGLHelper {

    private EGLDisplay mDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext mContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface mSurface = EGL14.EGL_NO_SURFACE;
    private EGLConfig mConfig;

    public void init(Surface surface) {
        mDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (mDisplay == EGL14.EGL_NO_DISPLAY) throw new RuntimeException("eglGetDisplay failed");

        int[] version = new int[2];
        if (!EGL14.eglInitialize(mDisplay, version, 0, version, 1))
            throw new RuntimeException("eglInitialize failed");

        int[] attribs = {
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        if (!EGL14.eglChooseConfig(mDisplay, attribs, 0, configs, 0, configs.length, numConfigs, 0)
            || numConfigs[0] == 0) {
            throw new RuntimeException("eglChooseConfig failed");
        }
        mConfig = configs[0];

        int[] ctxAttribs = { EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE };
        mContext = EGL14.eglCreateContext(mDisplay, mConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
        if (mContext == EGL14.EGL_NO_CONTEXT) throw new RuntimeException("eglCreateContext failed");

        mSurface = EGL14.eglCreateWindowSurface(mDisplay, mConfig, surface, new int[]{ EGL14.EGL_NONE }, 0);
        if (mSurface == EGL14.EGL_NO_SURFACE) throw new RuntimeException("eglCreateWindowSurface failed");

        makeCurrent();
    }

    public void makeCurrent() {
        if (!EGL14.eglMakeCurrent(mDisplay, mSurface, mSurface, mContext))
            throw new RuntimeException("eglMakeCurrent failed");
    }

    public void swapBuffers() {
        EGL14.eglSwapBuffers(mDisplay, mSurface);
    }

    public void destroy() {
        if (mDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(mDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (mSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(mDisplay, mSurface);
            if (mContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(mDisplay, mContext);
            EGL14.eglTerminate(mDisplay);
        }
        mDisplay = EGL14.EGL_NO_DISPLAY;
        mContext = EGL14.EGL_NO_CONTEXT;
        mSurface = EGL14.EGL_NO_SURFACE;
    }
}
