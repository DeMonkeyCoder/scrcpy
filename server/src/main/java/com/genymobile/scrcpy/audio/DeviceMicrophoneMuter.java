package com.genymobile.scrcpy.audio;

import com.genymobile.scrcpy.AndroidVersions;
import com.genymobile.scrcpy.FakeContext;
import com.genymobile.scrcpy.util.Ln;

import android.annotation.TargetApi;
import android.content.Context;
import android.media.AudioManager;
import android.os.Handler;
import android.os.HandlerThread;

/**
 * Mute the device microphone during phone calls.
 * <p>
 * On some devices, the audio injected into a phone call is mixed with the device microphone instead of replacing it.
 */
@TargetApi(AndroidVersions.API_31_ANDROID_12)
public final class DeviceMicrophoneMuter {

    private final AudioManager audioManager = (AudioManager) FakeContext.get().getSystemService(Context.AUDIO_SERVICE);
    private final HandlerThread thread = new HandlerThread("mic-muter");

    private Handler handler;
    private AudioManager.OnModeChangedListener listener;

    // Only accessed from the handler thread
    private boolean inCall;
    private boolean muted; // by this class: a microphone muted by the user must stay muted

    public void start() {
        thread.start();
        handler = new Handler(thread.getLooper());
        listener = this::onModeChanged;
        audioManager.addOnModeChangedListener(handler::post, listener);
        // The listener is only called on changes, but a phone call may be active already
        handler.post(() -> onModeChanged(audioManager.getMode()));
    }

    private void onModeChanged(int mode) {
        boolean wasInCall = inCall;
        inCall = mode == AudioManager.MODE_IN_CALL;
        if (inCall && !wasInCall) {
            mute();
        } else if (!inCall && wasInCall) {
            unmute();
        }
    }

    private void mute() {
        if (audioManager.isMicrophoneMute()) {
            return;
        }
        audioManager.setMicrophoneMute(true);
        if (audioManager.isMicrophoneMute()) {
            muted = true;
            Ln.d("Phone call started, device microphone muted");
        } else {
            Ln.w("Could not mute the device microphone");
        }
    }

    private void unmute() {
        if (muted) {
            muted = false;
            audioManager.setMicrophoneMute(false);
            Ln.d("Device microphone unmuted");
        }
    }

    public void stop() {
        if (listener != null) {
            audioManager.removeOnModeChangedListener(listener);
            // The phone call may continue without scrcpy
            handler.post(this::unmute);
            thread.quitSafely();
        }
    }

    /**
     * Once stopped, wait for the device microphone to be restored.
     */
    public void join() throws InterruptedException {
        thread.join();
    }
}
