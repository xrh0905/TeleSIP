package org.telesip.probe;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Bundle;
import android.os.Handler;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Synthetic video sink for InCallUI surfaces.
 *
 * Preview: EGL colour bars drawn directly to the preview Surface.
 * Display: generated frames -> H.264 MediaCodec encoder -> H.264 decoder -> display Surface.
 * No camera, microphone, or network is used.
 */
final class VideoPipeline {
    interface Log {
        void line(String message);
    }

    static final int WIDTH = 640;
    static final int HEIGHT = 360;
    static final int FPS = 15;
    static final int BITRATE = 600_000;
    private static final long FRAME_PERIOD_NS = 1_000_000_000L / FPS;

    private final String tag;
    private final Log log;
    private final Handler callbackHandler;
    private final Thread thread;
    private final Object lock = new Object();

    private Surface previewSurface;
    private Surface displaySurface;
    private boolean previewDirty = true;
    private boolean displayDirty = true;
    private boolean stopped;

    // Worker-thread state.
    private EglCanvas previewGl;
    private EglCanvas encoderGl;
    private MediaCodec encoder;
    private MediaCodec decoder;
    private Surface encoderInput;
    private byte[] csd;
    private boolean decoderHasCsd;
    private boolean needKey = true;
    private boolean decoderFormatLogged;
    private final ArrayDeque<Frame> pending = new ArrayDeque<>();
    private final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
    private long previewFrames;
    private long loopFrameIndex;
    private long encodedFrames;
    private long decodedFrames;
    private long droppedFrames;
    private volatile long bytesOut;
    private long framesSinceStats;
    private volatile int loopGeneration;
    private AtomicLong renderedFrames = new AtomicLong();

    private static final class Frame {
        final byte[] data;
        final long ptsUs;
        final int flags;

        Frame(byte[] data, long ptsUs, int flags) {
            this.data = data;
            this.ptsUs = ptsUs;
            this.flags = flags;
        }
    }

    VideoPipeline(String tag, Handler callbackHandler, Log log,
            Surface preview, Surface display) {
        this.tag = tag;
        this.callbackHandler = callbackHandler;
        this.log = log;
        this.previewSurface = preview;
        this.displaySurface = display;
        this.thread = new Thread(this::run, "ProbeVideo-" + tag.replace(' ', '_').replace('#', '_'));
        this.thread.setDaemon(true);
    }

    void start() {
        thread.start();
    }

    void setPreviewSurface(Surface surface) {
        synchronized (lock) {
            previewSurface = surface;
            previewDirty = true;
            lock.notifyAll();
        }
    }

    void setDisplaySurface(Surface surface) {
        synchronized (lock) {
            displaySurface = surface;
            displayDirty = true;
            lock.notifyAll();
        }
    }

    long bytesOut() {
        return bytesOut;
    }

    void stop() {
        synchronized (lock) {
            if (stopped) return;
            stopped = true;
            lock.notifyAll();
        }
        try {
            thread.join(1500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (thread.isAlive()) emit("VIDEO pipeline thread still stopping");
    }

    private void run() {
        try {
            while (true) {
                Surface nextPreview = null;
                Surface nextDisplay = null;
                boolean previewChanged = false;
                boolean displayChanged = false;
                synchronized (lock) {
                    if (stopped) break;
                    if (previewDirty) {
                        nextPreview = previewSurface;
                        previewDirty = false;
                        previewChanged = true;
                    }
                    if (displayDirty) {
                        nextDisplay = displaySurface;
                        displayDirty = false;
                        displayChanged = true;
                    }
                }
                if (previewChanged) applyPreview(nextPreview);
                if (displayChanged) applyDisplay(nextDisplay);

                if (previewGl == null && encoder == null) {
                    waitLocked(20_000_000L);
                    continue;
                }
                long now = System.nanoTime();
                long due = pipelineDue(now);
                if (now < due) {
                    waitLocked(Math.min(due - now, 20_000_000L));
                    continue;
                }
                scheduleNext(now);

                if (previewGl != null) renderPreview();
                if (encoder != null && decoder != null) renderLoopback();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            emit("VIDEO worker fatal " + describe(t));
        } finally {
            closePreview();
            closeLoopback();
            emit("VIDEO pipeline stopped");
        }
    }

    private long nextDue = 0;

    private long pipelineDue(long now) {
        if (nextDue == 0 || nextDue < now - FRAME_PERIOD_NS * 2) nextDue = now;
        return nextDue;
    }

    private void scheduleNext(long now) {
        nextDue = Math.max(now, nextDue) + FRAME_PERIOD_NS;
        if (nextDue < now + FRAME_PERIOD_NS) nextDue = now + FRAME_PERIOD_NS;
    }

    private void waitLocked(long nanos) throws InterruptedException {
        if (nanos <= 0) return;
        synchronized (lock) {
            if (stopped || previewDirty || displayDirty) return;
            long millis = nanos / 1_000_000L;
            int rem = (int) (nanos % 1_000_000L);
            lock.wait(millis, rem);
        }
    }

    private void renderPreview() {
        try {
            previewGl.render(previewFrames, 0, false);
            previewFrames++;
        } catch (Throwable t) {
            emit("VIDEO preview render FAIL " + describe(t));
            closePreview();
        }
    }

    private void renderLoopback() {
        try {
            long ptsNs = loopFrameIndex * 1_000_000_000L / FPS;
            encoderGl.render(loopFrameIndex, ptsNs, true);
            loopFrameIndex++;
            drainEncoder();
            pumpDecoder();
        } catch (Throwable t) {
            emit("VIDEO loopback FAIL frame=" + loopFrameIndex + " " + describe(t));
            closeLoopback();
            return;
        }
        framesSinceStats++;
        if (framesSinceStats >= FPS * 2) {
            framesSinceStats = 0;
            emit("VIDEO loopback enc=" + encodedFrames + " dec=" + decodedFrames
                + " rendered=" + renderedFrames.get() + " dropped=" + droppedFrames
                + " bytes=" + bytesOut);
        }
    }

    private void applyPreview(Surface surface) {
        closePreview();
        if (surface == null) return;
        if (!surface.isValid()) {
            emit("VIDEO preview surface INVALID");
            return;
        }
        // Surface.setDefaultBufferSize is hidden, so EGL uses the buffer size supplied by InCallUI.
        try {
            previewGl = EglCanvas.create(surface, false);
            emit("VIDEO preview EGL ready " + previewGl.width + "x" + previewGl.height);
        } catch (Throwable t) {
            previewGl = null;
            emit("VIDEO preview EGL FAIL " + describe(t));
        }
    }

    private void closePreview() {
        if (previewGl == null) return;
        previewGl.release();
        previewGl = null;
        emit("VIDEO preview detached");
    }

    private void applyDisplay(Surface surface) {
        closeLoopback();
        if (surface == null) return;
        if (!surface.isValid()) {
            emit("VIDEO display surface INVALID");
            return;
        }
        startLoopback(surface);
    }

    private void startLoopback(Surface surface) {
        emit("VIDEO loopback start display=" + ProbeLines.surfaceDesc(surface));
        renderedFrames = new AtomicLong();
        try {
            decoder = MediaCodec.createDecoderByType("video/avc");
            MediaFormat decoderFormat = MediaFormat.createVideoFormat("video/avc", WIDTH, HEIGHT);
            decoder.configure(decoderFormat, surface, null, 0);
            final int generation = ++loopGeneration;
            final AtomicLong counter = renderedFrames;
            final AtomicBoolean first = new AtomicBoolean(false);
            decoder.setOnFrameRenderedListener((codec, presentationTimeUs, nanoTime) -> {
                long count = counter.incrementAndGet();
                if (generation == loopGeneration && first.compareAndSet(false, true)) {
                    emit("VIDEO display first frame rendered frames=" + count
                        + " ptsUs=" + presentationTimeUs);
                }
            }, callbackHandler);
            decoder.start();

            encoder = MediaCodec.createEncoderByType("video/avc");
            MediaFormat encoderFormat = MediaFormat.createVideoFormat("video/avc", WIDTH, HEIGHT);
            encoderFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            encoderFormat.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE);
            encoderFormat.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
            encoderFormat.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            encoder.configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoderInput = encoder.createInputSurface();
            encoder.start();
            encoderGl = EglCanvas.create(encoderInput, true);
        } catch (Throwable t) {
            emit("VIDEO loopback setup FAIL " + describe(t));
            closeLoopback();
            return;
        }

        pending.clear();
        csd = null;
        decoderHasCsd = false;
        needKey = true;
        decoderFormatLogged = false;
        loopFrameIndex = 0;
        encodedFrames = 0;
        decodedFrames = 0;
        droppedFrames = 0;
        bytesOut = 0;
        framesSinceStats = 0;
        requestSyncFrame();
        emit("VIDEO loopback ready " + WIDTH + "x" + HEIGHT + "@" + FPS
            + " bitrate=" + BITRATE + " (synthetic, no camera)");
    }

    private void closeLoopback() {
        boolean hadPipeline = encoder != null || decoder != null || encoderGl != null;
        loopGeneration++;
        if (encoderGl != null) {
            encoderGl.release();
            encoderGl = null;
        }
        if (encoder != null) {
            try {
                encoder.stop();
            } catch (Throwable ignored) {
            }
            try {
                encoder.release();
            } catch (Throwable ignored) {
            }
            encoder = null;
        }
        if (encoderInput != null) {
            try {
                encoderInput.release();
            } catch (Throwable ignored) {
            }
            encoderInput = null;
        }
        if (decoder != null) {
            try {
                decoder.stop();
            } catch (Throwable ignored) {
            }
            try {
                decoder.release();
            } catch (Throwable ignored) {
            }
            decoder = null;
        }
        pending.clear();
        csd = null;
        decoderHasCsd = false;
        needKey = true;
        loopFrameIndex = 0;
        nextDue = 0;
        if (hadPipeline) emit("VIDEO loopback released");
    }

    private void requestSyncFrame() {
        if (encoder == null) return;
        try {
            Bundle params = new Bundle();
            params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            encoder.setParameters(params);
        } catch (Throwable t) {
            emit("VIDEO request sync FAIL " + describe(t));
        }
    }

    private void drainEncoder() {
        if (encoder == null) return;
        while (encoder != null) {
            int index = encoder.dequeueOutputBuffer(bufferInfo, 0);
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) break;
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat format = encoder.getOutputFormat();
                emit("VIDEO encoder format " + format.getString(MediaFormat.KEY_MIME));
                byte[] formatCsd = readCsd(format);
                if (formatCsd != null) {
                    boolean changed = !Arrays.equals(csd, formatCsd);
                    csd = formatCsd;
                    emit("VIDEO encoder format csd bytes=" + formatCsd.length);
                    if (changed) {
                        decoderHasCsd = false;
                        needKey = true;
                        queueDecoderCsd();
                    }
                }
                continue;
            }
            if (index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED || index < 0) continue;

            ByteBuffer buffer = encoder.getOutputBuffer(index);
            if (buffer == null || bufferInfo.size <= 0) {
                encoder.releaseOutputBuffer(index, false);
                continue;
            }
            buffer.position(bufferInfo.offset);
            buffer.limit(bufferInfo.offset + bufferInfo.size);
            byte[] data = new byte[bufferInfo.size];
            buffer.get(data);
            boolean config = (bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
            boolean key = (bufferInfo.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
            long ptsUs = bufferInfo.presentationTimeUs;
            encoder.releaseOutputBuffer(index, false);
            encodedFrames++;
            bytesOut += data.length;

            if (config) {
                boolean changed = !Arrays.equals(csd, data);
                csd = data;
                emit("VIDEO encoder csd bytes=" + data.length);
                if (changed) {
                    decoderHasCsd = false;
                    needKey = true;
                    queueDecoderCsd();
                }
                continue;
            }
            pending.addLast(new Frame(data, ptsUs,
                key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0));
            while (pending.size() > 24) {
                pending.removeFirst();
                droppedFrames++;
            }
        }
    }

    private static byte[] readCsd(MediaFormat format) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (String key : new String[]{"csd-0", "csd-1", "csd-2"}) {
            try {
                ByteBuffer buffer = format.getByteBuffer(key);
                if (buffer == null) continue;
                ByteBuffer copy = buffer.duplicate();
                byte[] bytes = new byte[copy.remaining()];
                copy.get(bytes);
                out.write(bytes, 0, bytes.length);
            } catch (RuntimeException ignored) {
            }
        }
        return out.size() == 0 ? null : out.toByteArray();
    }

    private void queueDecoderCsd() {
        if (decoder == null || csd == null || decoderHasCsd) return;
        int index = decoder.dequeueInputBuffer(3000);
        if (index < 0) return;
        ByteBuffer input = decoder.getInputBuffer(index);
        if (input == null || csd.length > input.capacity()) {
            if (input != null) decoder.queueInputBuffer(index, 0, 0, 0, 0);
            emit("VIDEO decoder csd rejected (size=" + csd.length + ")");
            return;
        }
        input.clear();
        input.put(csd);
        decoder.queueInputBuffer(index, 0, csd.length, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
        decoderHasCsd = true;
        needKey = true;
        emit("VIDEO decoder csd queued bytes=" + csd.length);
    }

    private void pumpDecoder() {
        if (decoder == null) return;
        if (!decoderHasCsd && csd != null) queueDecoderCsd();

        while (decoder != null && !pending.isEmpty() && decoderHasCsd) {
            Frame frame = pending.peekFirst();
            if (needKey && (frame.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) == 0) {
                pending.removeFirst();
                droppedFrames++;
                continue;
            }
            int index = decoder.dequeueInputBuffer(0);
            if (index < 0) break;
            ByteBuffer input = decoder.getInputBuffer(index);
            if (input == null) {
                decoder.queueInputBuffer(index, 0, 0, 0, 0);
                break;
            }
            if (frame.data.length > input.capacity()) {
                decoder.queueInputBuffer(index, 0, 0, frame.ptsUs, 0);
                pending.removeFirst();
                droppedFrames++;
                continue;
            }
            input.clear();
            input.put(frame.data);
            decoder.queueInputBuffer(index, 0, frame.data.length, frame.ptsUs, frame.flags);
            if (needKey) needKey = false;
            pending.removeFirst();
        }

        while (decoder != null) {
            int index = decoder.dequeueOutputBuffer(bufferInfo, 0);
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) break;
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (!decoderFormatLogged) {
                    decoderFormatLogged = true;
                    MediaFormat format = decoder.getOutputFormat();
                    emit("VIDEO decoder format " + format.getInteger(MediaFormat.KEY_WIDTH)
                        + "x" + format.getInteger(MediaFormat.KEY_HEIGHT));
                }
                continue;
            }
            if (index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED || index < 0) continue;
            boolean render = bufferInfo.size > 0;
            decoder.releaseOutputBuffer(index, render);
            if (render) decodedFrames++;
        }
    }

    private void emit(String message) {
        callbackHandler.post(() -> log.line(message));
    }

    private static String describe(Throwable t) {
        String message = t.getMessage();
        if (message == null) message = "";
        message = message.replace('\n', ' ').replace('\r', ' ').trim();
        return t.getClass().getSimpleName() + (message.isEmpty() ? "" : ": " + message);
    }

    private static final class EglCanvas {
        private final EGLDisplay display;
        private final EGLContext context;
        private final EGLSurface surface;
        final int width;
        final int height;

        private EglCanvas(EGLDisplay display, EGLContext context, EGLSurface surface,
                int width, int height) {
            this.display = display;
            this.context = context;
            this.surface = surface;
            this.width = width;
            this.height = height;
        }

        static EglCanvas create(Surface window, boolean recordable) {
            if (window == null || !window.isValid()) {
                throw new IllegalArgumentException("surface is null or invalid");
            }
            EGLDisplay display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (display == EGL14.EGL_NO_DISPLAY) throw eglError("eglGetDisplay");
            int[] version = new int[2];
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
                throw eglError("eglInitialize");
            }
            EGLConfig config = chooseConfig(display, recordable);
            int[] contextAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
            EGLContext context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                contextAttribs, 0);
            if (context == null || context == EGL14.EGL_NO_CONTEXT) {
                throw eglError("eglCreateContext");
            }
            EGLSurface surface = EGL14.eglCreateWindowSurface(display, config, window,
                new int[]{EGL14.EGL_NONE}, 0);
            if (surface == null || surface == EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroyContext(display, context);
                throw eglError("eglCreateWindowSurface");
            }
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
                EGL14.eglDestroySurface(display, surface);
                EGL14.eglDestroyContext(display, context);
                throw eglError("eglMakeCurrent");
            }
            int[] value = new int[1];
            int width = EGL14.eglQuerySurface(display, surface, EGL14.EGL_WIDTH, value, 0)
                ? value[0] : 0;
            int height = EGL14.eglQuerySurface(display, surface, EGL14.EGL_HEIGHT, value, 0)
                ? value[0] : 0;
            if (width <= 0 || height <= 0) width = WIDTH;
            if (height <= 0) height = HEIGHT;
            return new EglCanvas(display, context, surface, width, height);
        }

        private static EGLConfig chooseConfig(EGLDisplay display, boolean recordable) {
            int[][] candidates = recordable
                ? new int[][]{
                    {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                        EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE},
                    {EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                        EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE}
                }
                : new int[][]{
                    {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT, EGL14.EGL_NONE},
                    {EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT, EGL14.EGL_NONE}
                };
            EGLConfig[] configs = new EGLConfig[1];
            int[] count = new int[1];
            for (int[] attribs : candidates) {
                if (EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0)
                        && count[0] > 0 && configs[0] != null) {
                    return configs[0];
                }
            }
            throw eglError("eglChooseConfig(recordable=" + recordable + ")");
        }

        private static IllegalStateException eglError(String operation) {
            return new IllegalStateException(operation + " err=0x"
                + Integer.toHexString(EGL14.eglGetError()));
        }

        void render(long frameIndex, long ptsNanos, boolean setPresentationTime) {
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
                throw eglError("eglMakeCurrent(render)");
            }
            int w = width;
            int h = height;
            GLES20.glViewport(0, 0, w, h);
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            GLES20.glEnable(GLES20.GL_SCISSOR_TEST);

            int[] bars = {
                0xffffffff, 0xffffff00, 0xff00ffff, 0xff00ff00,
                0xffff00ff, 0xffff0000, 0xff0000ff, 0xff141414
            };
            float channel = 1f / 255f;
            for (int i = 0; i < bars.length; i++) {
                int x0 = i * w / bars.length;
                int x1 = (i + 1) * w / bars.length;
                int color = bars[i];
                GLES20.glScissor(x0, 0, Math.max(1, x1 - x0), h);
                GLES20.glClearColor(((color >> 16) & 0xff) * channel,
                    ((color >> 8) & 0xff) * channel, (color & 0xff) * channel, 1f);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            }

            int blockW = Math.max(8, w / 10);
            int blockH = Math.max(8, h / 10);
            int travel = Math.max(1, w - blockW);
            int step = Math.max(2, w / 120);
            int x = (int) ((frameIndex * step) % (travel + 1));
            int amplitude = Math.max(0, h / 4 - blockH / 2);
            int centerY = h / 2 - blockH / 2;
            int y = centerY + (int) Math.round(Math.sin(frameIndex / 8.0) * amplitude);
            if (y < 0) y = 0;
            if (y > h - blockH) y = h - blockH;
            float pulse = ((frameIndex / FPS) & 1) == 0 ? 1f : 0.05f;
            GLES20.glScissor(x, y, blockW, blockH);
            GLES20.glClearColor(pulse, pulse, pulse, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST);

            int glError = GLES20.glGetError();
            if (glError != GLES20.GL_NO_ERROR) {
                throw new IllegalStateException("glError=0x" + Integer.toHexString(glError));
            }
            if (setPresentationTime) {
                if (!EGLExt.eglPresentationTimeANDROID(display, surface, ptsNanos)) {
                    throw eglError("eglPresentationTimeANDROID");
                }
            }
            if (!EGL14.eglSwapBuffers(display, surface)) {
                throw eglError("eglSwapBuffers");
            }
        }

        void release() {
            try {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT);
            } catch (Throwable ignored) {
            }
            try {
                if (surface != null && surface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(display, surface);
                }
            } catch (Throwable ignored) {
            }
            try {
                if (context != null && context != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(display, context);
                }
            } catch (Throwable ignored) {
            }
        }
    }
}
