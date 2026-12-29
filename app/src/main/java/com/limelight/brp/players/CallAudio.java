package com.limelight.brp.players;

import android.annotation.TargetApi;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import com.limelight.R;

import java.util.ArrayList;
import java.util.List;

/**
 * Where the voices of the call are heard, and what happens when a phone call comes in.
 * The sound of the game is another stream and keeps its own volume.
 */
@TargetApi(26)
public final class CallAudio {
    /** In this order when nothing was chosen: what the person put on their head comes before the speaker. */
    private static final int[] PREFERRED = {AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE};

    private final PlayersHub hub;
    private final AudioManager manager;
    private final Handler main = new Handler(Looper.getMainLooper());
    private AudioFocusRequest focus;
    private boolean lost, wasTalking;
    private int chosen; // 0: by itself

    CallAudio(PlayersHub hub) {
        this.hub = hub;
        this.manager = (AudioManager) hub.context.getSystemService(Context.AUDIO_SERVICE);
    }

    /** Another app or a phone call has the sound now. */
    boolean interrupted() {
        return lost;
    }

    void follow(CallView view) {
        boolean on = view.state == CallView.State.CALLING || view.state == CallView.State.ACTIVE;
        if (on && focus == null) {
            if (!take(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)) {
                taken();
            }
            chosen = 0;
            manager.setMode(AudioManager.MODE_IN_COMMUNICATION);
            manager.registerAudioDeviceCallback(devices, main);
            route();
        } else if (!on && focus != null) {
            manager.unregisterAudioDeviceCallback(devices);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                manager.clearCommunicationDevice();
            } else {
                manager.stopBluetoothSco();
                manager.setBluetoothScoOn(false);
                manager.setSpeakerphoneOn(false);
            }
            manager.setMode(AudioManager.MODE_NORMAL);
            manager.abandonAudioFocusRequest(focus);
            focus = null;
            lost = wasTalking = false;
        }
    }

    /** False while a phone call has the sound; Android then gives it when that call is over. */
    private boolean take(int gain) {
        focus = new AudioFocusRequest.Builder(gain)
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(this::focusChanged, main).build();
        return manager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }

    private void taken() {
        lost = true;
        wasTalking = !hub.call().muted;
        hub.players().setMuted(true);
        hub.players().setVoiceVolume(0);
        main.post(() -> { // after the pages follow the call: a new one closes the notice of the call before
            if (lost) {
                hub.tell(R.string.players_sound_taken);
            }
        });
    }

    private void focusChanged(int change) {
        if (focus == null) {
            return;
        }
        if (change == AudioManager.AUDIOFOCUS_GAIN
                || change == AudioManager.AUDIOFOCUS_LOSS && take(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)) {
            // Also when music or a video began: it plays softer, and the call goes on.
            if (lost) {
                back();
            }
        } else if (change != AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK && !lost) {
            taken();
        }
    }

    private void back() {
        lost = false;
        hub.past(R.string.players_sound_taken);
        manager.setMode(AudioManager.MODE_IN_COMMUNICATION);
        route();
        hub.players().setVoiceVolume(hub.volume() / 100.0);
        if (wasTalking && !hub.pushToTalk()) {
            hub.setMuted(false);
        }
        wasTalking = false;
    }

    private final AudioDeviceCallback devices = new AudioDeviceCallback() {
        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
            route();
            hub.outputsChanged();
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
            route();
            hub.outputsChanged();
        }
    };

    /** The types of {@link AudioDeviceInfo} the voices can play on now, one of each. */
    public List<Integer> outputs() {
        List<AudioDeviceInfo> present = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                ? manager.getAvailableCommunicationDevices() : List.of(manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS));
        List<Integer> types = new ArrayList<>();
        for (int type : PREFERRED) {
            if (find(present, type) != null) {
                types.add(type);
            }
        }
        return types;
    }

    private static AudioDeviceInfo find(List<AudioDeviceInfo> devices, int type) {
        for (AudioDeviceInfo device : devices) {
            if (device.getType() == type) {
                return device;
            }
        }
        return null;
    }

    public int output() {
        List<Integer> present = outputs();
        return present.contains(chosen) ? chosen : present.isEmpty() ? 0 : present.get(0);
    }

    public void choose(int type) {
        chosen = type;
        route();
    }

    private void route() {
        int type = output();
        if (focus == null || type == 0) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            AudioDeviceInfo device = find(manager.getAvailableCommunicationDevices(), type);
            AudioDeviceInfo now = manager.getCommunicationDevice();
            if (device != null && (now == null || now.getId() != device.getId())) {
                manager.setCommunicationDevice(device);
            }
            return;
        }
        boolean bluetooth = type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO;
        if (bluetooth != manager.isBluetoothScoOn()) {
            if (bluetooth) {
                manager.startBluetoothSco();
            } else {
                manager.stopBluetoothSco();
            }
            manager.setBluetoothScoOn(bluetooth);
        }
        manager.setSpeakerphoneOn(type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER);
    }
}
