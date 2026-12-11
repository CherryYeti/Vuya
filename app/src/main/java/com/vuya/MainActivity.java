package com.vuya;

import android.Manifest;
import android.app.NativeActivity;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.view.Surface;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Gear VR activity. The native thread (main.cpp) runs the VR frame loop and calls the {@code on*}
 * methods below. Those only hand events to {@link VrMenu}, which runs on its own thread so that
 * drawing the UI never stalls a VR frame; native calls the menu needs go back through
 * {@link #runOnVrThread}.
 */
public class MainActivity extends NativeActivity {
    static {
        System.loadLibrary("vrapi");
        System.loadLibrary("vuya");
    }

    // Player states (Player::State).
    static final int STATE_NONE = -1;
    static final int STATE_OPENING = 0;
    static final int STATE_PLAYING = 1;
    static final int STATE_ENDED = 2;
    static final int STATE_ERROR = 3;

    /** Player state published by the VR thread every frame, read by the menu thread. */
    static final class PlayerStatus {
        volatile int session = -1;  // which play request the values below belong to
        volatile int state = STATE_NONE;
        volatile boolean paused;
        volatile boolean reconnecting;  // connection lost; the player keeps trying
        volatile String error;          // why state is STATE_ERROR, for the user
        volatile double position;
        volatile double duration;
        volatile int mode;
        volatile int autoMode;  // layout the player would pick on its own; -1 until known
    }

    private static final int TICK_FRAMES = 6;  // menu tick at ~10 Hz
    private static final int STORAGE_REQUEST = 1;

    final PlayerStatus status = new PlayerStatus();
    /** Play session currently loaded in native code; only touched on the VR thread. */
    int vrSession = -1;
    private final ConcurrentLinkedQueue<Runnable> vrTasks = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean tickPending = new AtomicBoolean();
    private HandlerThread menuThread;
    private Handler menuHandler;
    private VrMenu menu;
    private int frame;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // Set up before NativeActivity starts the native thread, which calls into the menu.
        menuThread = new HandlerThread("VrMenu", Process.THREAD_PRIORITY_DISPLAY);
        menuThread.start();
        menuHandler = new Handler(menuThread.getLooper());
        menu = new VrMenu(this, menuHandler);
        super.onCreate(savedInstanceState);
        // Local videos ("This phone", SD cards). Gear VR shows the system prompt; if it is denied,
        // the browser explains where to allow access instead.
        if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.READ_EXTERNAL_STORAGE}, STORAGE_REQUEST);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == STORAGE_REQUEST) menuHandler.post(menu::onStorageAccessChanged);
    }

    @Override
    protected void onDestroy() {
        menu.shutdown();
        menuThread.quitSafely();
        super.onDestroy();
    }

    /** Queues work (native player calls) for the VR thread. */
    void runOnVrThread(Runnable task) {
        vrTasks.add(task);
    }

    // Called from native code on the VR thread.
    void onPanelSurface(Surface surface) { menuHandler.post(() -> menu.setSurface(surface)); }
    void onSubtitleSurface(Surface surface) { menuHandler.post(() -> menu.setSubtitleSurface(surface)); }
    void onSubtitle(String text) { menuHandler.post(() -> menu.showSubtitle(text)); }
    void onSubtitleImage(int[] pixels, int width, int height, int canvasWidth) {
        menuHandler.post(() -> menu.showSubtitleImage(pixels, width, height, canvasWidth));
    }
    void onPointer(float u, float v) { menuHandler.post(() -> menu.onPointer(u, v)); }
    void onTap() { menuHandler.post(menu::onTap); }
    void onSwipe(int direction) { menuHandler.post(() -> menu.onSwipe(direction)); }
    void onBack() { menuHandler.post(menu::onBack); }
    void onPress() { menuHandler.post(menu::onPress); }
    void onRelease() { menuHandler.post(menu::onRelease); }
    void onTouchMove(float delta) { menuHandler.post(() -> menu.onTouchMove(delta)); }
    void onTouchEnd() { menuHandler.post(menu::onTouchEnd); }

    void onVrFrame() {
        Runnable task;
        while ((task = vrTasks.poll()) != null) task.run();

        status.state = nativeState();
        if (status.state != STATE_ERROR) status.error = null;
        else if (status.error == null || status.session != vrSession) status.error = nativeErrorMessage();
        final String notice = nativeTakeNotice();
        if (notice != null) {
            final int session = vrSession;
            menuHandler.post(() -> menu.showNotice(session, notice));
        }
        status.paused = nativeIsPaused();
        status.reconnecting = nativeIsReconnecting();
        status.position = nativePosition();
        status.duration = nativeDuration();
        status.mode = nativeGetMode();
        status.autoMode = nativeAutoMode();
        status.session = vrSession;  // last, so a matching session implies fresh values

        if (++frame % TICK_FRAMES == 0 && tickPending.compareAndSet(false, true)) {
            menuHandler.post(() -> {
                tickPending.set(false);
                menu.onTick();
            });
        }
    }

    // Implemented in main.cpp; only call on the VR thread.
    native void nativePlay(String url, RandomSource smbSource, int nameHint, int savedMode, String[] subtitleNames,
                           byte[][] subtitleData);
    native void nativeStop();
    native int nativeState();
    native boolean nativeIsPaused();
    native boolean nativeIsReconnecting();
    native String nativeErrorMessage();
    native String nativeTakeNotice();
    native void nativeSetPaused(boolean paused);
    native void nativeSeek(double seconds);
    native double nativePosition();
    native double nativeDuration();
    native int nativeGetMode();
    native int nativeAutoMode();
    native void nativeSetMode(int mode);
    // `interactive` false shows a passive notice: no pointer and no dimming of the video.
    native void nativeSetPanelVisible(boolean visible, boolean interactive);
    native void nativeRecenter();
    native void nativeSetTilt(float degrees);
    native void nativeSetFisheyeFov(float degrees);
    native void nativeSetSpeed(double speed);
    // Positive plays the sound later than the picture.
    native void nativeSetAudioDelay(double seconds);
    // Flat screen: width and distance in meters, curve 0 (flat) to 1 (centered on the viewer).
    native void nativeSetScreen(float width, float distance, float curve);
    native void nativeShowQuitMenu();
    native void nativeSetLift(int slot, int id, boolean raised, float left, float top, float right, float bottom);
    native String[] nativeAudioTracks();
    native String[] nativeSubtitleTracks();
    native int nativeAudioTrack();
    native int nativeSubtitleTrack();
    native void nativeSelectAudioTrack(int index);
    native void nativeSelectSubtitleTrack(int index);
}
