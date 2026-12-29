package com.genymobile.scrcpy.audio;

import com.genymobile.scrcpy.AndroidVersions;
import com.genymobile.scrcpy.FakeContext;

import android.annotation.TargetApi;
import android.content.Context;
import android.media.AudioManager;
import android.os.Handler;
import android.os.HandlerThread;

import java.util.function.Consumer;

/**
 * Execute an action (from a separate thread) every time a phone call starts ({@code true}) or ends ({@code false}).
 */
@TargetApi(AndroidVersions.API_31_ANDROID_12)
public final class PhoneCallMonitor {

    // Let the system configure the audio of the phone call
    private static final int DELAY_MS = 500;

    private final AudioManager audioManager = (AudioManager) FakeContext.get().getSystemService(Context.AUDIO_SERVICE);
    private final HandlerThread thread = new HandlerThread("phone-call");
    private final Object token = new Object();
    private final Consumer<Boolean> action;

    private AudioManager.OnModeChangedListener listener;

    public PhoneCallMonitor(Consumer<Boolean> action) {
        this.action = action;
    }

    public void start() {
        thread.start();
        Handler handler = new Handler(thread.getLooper());
        listener = mode -> {
            boolean inCall = mode == AudioManager.MODE_IN_CALL;
            handler.removeCallbacksAndMessages(token);
            handler.postDelayed(() -> action.accept(inCall), token, inCall ? DELAY_MS : 0);
        };
        audioManager.addOnModeChangedListener(handler::post, listener);
        // A phone call may already be active
        handler.post(() -> listener.onModeChanged(audioManager.getMode()));
    }

    public void stop() {
        audioManager.removeOnModeChangedListener(listener);
        thread.quit();
    }

    /**
     * Once stopped, wait for the completion of the action if it is being executed.
     */
    public void join() throws InterruptedException {
        thread.join();
    }
}
