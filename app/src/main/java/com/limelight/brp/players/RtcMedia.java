package com.limelight.brp.players;

import android.annotation.TargetApi;
import android.content.Context;
import android.content.Intent;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.media.AudioAttributes;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;

import com.limelight.LimeLog;
import com.limelight.brp.players.CallView.LinkState;

import org.json.JSONObject;
import org.webrtc.AudioSource;
import org.webrtc.AudioTrack;
import org.webrtc.Camera2Enumerator;
import org.webrtc.CameraVideoCapturer;
import org.webrtc.DataChannel;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.MediaStreamTrack;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RTCStatsCollectorCallback;
import org.webrtc.RtpCapabilities;
import org.webrtc.RtpParameters;
import org.webrtc.RtpReceiver;
import org.webrtc.RtpSender;
import org.webrtc.RtpTransceiver;
import org.webrtc.ScreenCapturerAndroid;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.VideoCapturer;
import org.webrtc.VideoSource;
import org.webrtc.VideoTrack;
import org.webrtc.audio.JavaAudioDeviceModule;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The sound and pictures of a call, with WebRTC.
 *
 * Every connection carries three streams from the start (voice, camera, screen).
 * Turning one on or off is only sending or not sending, never a renegotiation, and a
 * source that nobody needs is closed: a muted microphone does not record.
 *
 * Public methods run on the session's loop. WebRTC calls back on its own threads;
 * those callbacks only pass data on to the loop.
 */
@TargetApi(26)
final class RtcMedia implements Media {
    private static final int VOICE = 0, CAMERA = 1, SCREEN = 2, LINES = 3;
    private static final int MAX_EARLY_CANDIDATES = 200;

    /** Largest side, frames per second, bits per second. The second one is for while a game is streamed. */
    private record Quality(int side, int rate, int bits) {
    }

    private static final Quality[] CAMERA_QUALITY = {new Quality(640, 20, 600_000), new Quality(480, 15, 350_000)};
    private static final Quality[] SCREEN_QUALITY = {new Quality(1280, 15, 1_800_000), new Quality(960, 10, 800_000)};

    interface Reports {
        void signal(String peer, String kind, long gen, JSONObject body);

        void link(String peer, long gen, LinkState link);

        /** "" is this device. */
        void speaking(String peer, boolean speaking);

        /** Null when it ended; "" is this device. */
        void picture(String peer, String kind, Picture picture);

        void sourceEnded(String kind, String reason);
    }

    private final Context context;
    private final Loop loop;
    private final Reports reports;
    private final Map<String, Peer> peers = new HashMap<>();

    private EglBase egl;
    private JavaAudioDeviceModule sound;
    private PeerConnectionFactory factory;
    private AudioSource voiceSource;
    private AudioTrack voice;
    private Speech ownSpeech;
    private Point captured;
    private boolean microphone;
    private Source camera, screen;
    private Set<String> viewers = Set.of();
    private boolean backCamera;
    private boolean playing;
    private double volume = 1;

    RtcMedia(Context context, Loop loop, Reports reports) {
        this.context = context.getApplicationContext();
        this.loop = loop;
        this.reports = reports;
    }

    // The call

    @Override
    public void begin() {
        if (factory != null) {
            return;
        }
        load(context);
        egl = EglBase.create();
        Speech own = new Speech(speaking -> loop.post(() -> reports.speaking("", speaking)));
        ownSpeech = own;
        sound = JavaAudioDeviceModule.builder(context)
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setSamplesReadyCallback(samples -> own.hear(ByteBuffer.wrap(samples.getData()), samples.getSampleRate()))
                .setAudioRecordErrorCallback(new JavaAudioDeviceModule.AudioRecordErrorCallback() {
                    @Override
                    public void onWebRtcAudioRecordInitError(String message) {
                        failed(message);
                    }

                    @Override
                    public void onWebRtcAudioRecordStartError(JavaAudioDeviceModule.AudioRecordStartErrorCode code, String message) {
                        forgetStart();
                        failed(message);
                    }

                    @Override
                    public void onWebRtcAudioRecordError(String message) {
                        failed(message);
                    }

                    private void failed(String message) {
                        LimeLog.warning("Players: microphone: " + message);
                        loop.post(RtcMedia.this::microphoneFailed);
                    }
                })
                .setAudioTrackErrorCallback(new JavaAudioDeviceModule.AudioTrackErrorCallback() {
                    @Override
                    public void onWebRtcAudioTrackInitError(String message) {
                        failed(message);
                    }

                    @Override
                    public void onWebRtcAudioTrackStartError(JavaAudioDeviceModule.AudioTrackStartErrorCode code, String message) {
                        failed(message);
                    }

                    @Override
                    public void onWebRtcAudioTrackError(String message) {
                        failed(message);
                    }

                    private void failed(String message) {
                        LimeLog.warning("Players: speaker: " + message);
                        loop.post(() -> reports.sourceEnded("speaker", "failed"));
                    }
                })
                .createAudioDeviceModule();
        PeerConnectionFactory.Options options = new PeerConnectionFactory.Options();
        options.networkIgnoreMask = PeerConnectionFactory.Options.ADAPTER_TYPE_LOOPBACK | PeerConnectionFactory.Options.ADAPTER_TYPE_CELLULAR;
        factory = PeerConnectionFactory.builder().setOptions(options).setAudioDeviceModule(sound)
                .setVideoEncoderFactory(new DefaultVideoEncoderFactory(egl.getEglBaseContext(), true, false))
                .setVideoDecoderFactory(new DefaultVideoDecoderFactory(egl.getEglBaseContext()))
                .createPeerConnectionFactory();
        voiceSource = factory.createAudioSource(new MediaConstraints());
        voice = factory.createAudioTrack("voice", voiceSource);
    }

    /** WebRTC ends the process when two threads load it for the first time at once. */
    private static synchronized void load(Context context) {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions());
    }

    /**
     * WebRTC remembers a start that failed as one that is still on, and takes the next one, for
     * another person or when the microphone is turned on again, as a mistake that ends the process.
     */
    private void forgetStart() {
        Object recorder = sound.audioInput;
        try {
            Field started = recorder.getClass().getDeclaredField("nativeCalledStartRecording");
            started.setAccessible(true);
            ((AtomicBoolean) started.get(recorder)).set(false);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("this version of WebRTC keeps its microphone in another way", e);
        }
    }

    @Override
    public void end() {
        if (factory == null) {
            return;
        }
        for (String peer : new ArrayList<>(peers.keySet())) {
            removePeer(peer);
        }
        microphone = false;
        ownSpeech.stop();
        camera = close(camera, Picture.CAMERA);
        stopScreen();
        voice.dispose();
        voiceSource.dispose();
        factory.dispose();
        sound.release();
        egl.release();
        factory = null;
        voice = null;
    }

    void setPlaying(boolean playing) {
        this.playing = playing;
        if (camera != null) {
            camera.adapt(quality(CAMERA));
        }
        if (screen != null) {
            screen.adapt(quality(SCREEN));
        }
        for (Peer peer : peers.values()) {
            peer.send();
        }
    }

    private Quality quality(int line) {
        return (line == CAMERA ? CAMERA_QUALITY : SCREEN_QUALITY)[playing ? 1 : 0];
    }

    void setVolume(double volume) {
        this.volume = volume;
        for (Peer peer : peers.values()) {
            peer.setVolume();
        }
    }

    /** What WebRTC measured on every connection, for tests and measurements. */
    void statistics(RTCStatsCollectorCallback told) {
        for (Peer peer : peers.values()) {
            peer.connection.getStats(told);
        }
    }

    // People

    @Override
    public void addPeer(String id, boolean offer, long gen) {
        if (factory == null) {
            return;
        }
        removePeer(id);
        Peer peer = new Peer(id, gen);
        peers.put(id, peer);
        PeerConnection.RTCConfiguration configuration = new PeerConnection.RTCConfiguration(List.of());
        configuration.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        configuration.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE;
        configuration.rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE;
        configuration.tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED;
        configuration.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY;
        peer.connection = factory.createPeerConnection(configuration, peer);
        if (peer.connection == null) {
            reports.link(id, gen, LinkState.FAILED);
            return;
        }
        if (offer) {
            peer.connection.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO);
            List<RtpCapabilities.CodecCapability> pictures = new ArrayList<>();
            for (RtpCapabilities.CodecCapability codec : factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs) {
                if (codec.name.equalsIgnoreCase("VP8") || codec.name.equalsIgnoreCase("rtx")) {
                    pictures.add(codec);
                }
            }
            for (int line = CAMERA; line < LINES; line++) {
                peer.connection.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).setCodecPreferences(pictures);
            }
            peer.lines = peer.connection.getTransceivers();
            peer.send();
            peer.describe(true);
        }
    }

    @Override
    public void removePeer(String id) {
        Peer peer = peers.remove(id);
        if (peer != null) {
            peer.close();
        }
    }

    @Override
    public void signal(String id, String kind, long gen, JSONObject body) {
        Peer peer = peers.get(id);
        if (peer == null) {
            return;
        }
        if (kind.equals("offer") && gen > peer.gen) {
            addPeer(id, false, gen);
            peer = peers.get(id);
        }
        if (gen != peer.gen || peer.connection == null) {
            return;
        }
        if (kind.equals("ice")) {
            peer.candidate(body);
        } else if ((kind.equals("offer") || kind.equals("answer")) && body.opt("sdp") instanceof String sdp && !peer.described) {
            peer.described = true;
            peer.hear(kind.equals("offer"), sdp);
        }
    }

    /** The address of a UDP candidate, "" for anything else. */
    static String candidateHost(String candidate) {
        String[] parts = candidate.replaceFirst("^candidate:", "").trim().split("\\s+");
        return parts.length >= 8 && parts[2].equalsIgnoreCase("udp") && parts[6].equals("typ") ? parts[4] : "";
    }

    private final class Peer implements PeerConnection.Observer {
        private final String id;
        private final long gen;
        private final List<IceCandidate> early = new ArrayList<>();
        private final Speech speech;
        private PeerConnection connection;
        private List<RtpTransceiver> lines = List.of();
        private AudioTrack heard;
        private boolean described; // the other side's description arrived
        private boolean ready; // and WebRTC took it

        Peer(String id, long gen) {
            this.id = id;
            this.gen = gen;
            this.speech = new Speech(speaking -> loop.post(() -> {
                if (here() || !speaking) {
                    reports.speaking(id, speaking);
                }
            }));
        }

        private boolean here() {
            return peers.get(id) == this;
        }

        private void later(Runnable work) {
            loop.post(() -> {
                if (here()) {
                    work.run();
                }
            });
        }

        void close() {
            if (connection != null) {
                connection.dispose();
            }
            speech.stop();
            reports.picture(id, Picture.CAMERA, null);
            reports.picture(id, Picture.SCREEN, null);
        }

        void describe(boolean offer) {
            SdpObserver made = new Described() {
                @Override
                public void onCreateSuccess(SessionDescription description) {
                    later(() -> connection.setLocalDescription(new Described() {
                        @Override
                        public void onSetSuccess() {
                            later(() -> {
                                // An answering line takes its limits only from here on.
                                send();
                                reports.signal(id, offer ? "offer" : "answer", gen, Protocol.object("sdp", description.description));
                            });
                        }
                    }, description));
                }
            };
            if (offer) {
                connection.createOffer(made, new MediaConstraints());
            } else {
                connection.createAnswer(made, new MediaConstraints());
            }
        }

        void hear(boolean offer, String sdp) {
            connection.setRemoteDescription(new Described() {
                @Override
                public void onSetSuccess() {
                    later(() -> heard(offer));
                }
            }, new SessionDescription(offer ? SessionDescription.Type.OFFER : SessionDescription.Type.ANSWER, sdp));
        }

        private void heard(boolean offer) {
            lines = connection.getTransceivers();
            if (lines.size() != LINES) {
                reports.link(id, gen, LinkState.FAILED);
                return;
            }
            if (offer) {
                for (RtpTransceiver line : lines) {
                    line.setDirection(RtpTransceiver.RtpTransceiverDirection.SEND_RECV);
                }
                send();
                describe(false);
            }
            ready = true;
            for (IceCandidate candidate : early) {
                connection.addIceCandidate(candidate);
            }
            early.clear();
            if (lines.get(VOICE).getReceiver().track() instanceof AudioTrack track) {
                heard = track;
                track.addSink((data, bits, rate, channels, frames, time) -> speech.hear(data, rate * channels));
                setVolume();
            }
            show(CAMERA, Picture.CAMERA);
            show(SCREEN, Picture.SCREEN);
        }

        private void show(int line, String kind) {
            if (lines.get(line).getReceiver().track() instanceof VideoTrack track) {
                Picture picture = new Picture(egl.getEglBaseContext());
                track.addSink(picture);
                reports.picture(id, kind, picture);
            }
        }

        void setVolume() {
            if (heard != null) {
                heard.setVolume(volume);
            }
        }

        /** What this person receives now, of what is open here. */
        void send() {
            if (lines.size() != LINES) {
                return;
            }
            send(VOICE, microphone ? voice : null);
            send(CAMERA, camera != null ? camera.track : null);
            send(SCREEN, screen != null && viewers.contains(id) ? screen.track : null);
        }

        private void send(int line, MediaStreamTrack track) {
            RtpSender sender = lines.get(line).getSender();
            sender.setTrack(track, false);
            RtpParameters parameters = sender.getParameters();
            if (parameters.encodings.isEmpty()) {
                return;
            }
            if (line == VOICE) {
                // A line without a track still opens the microphone, unless it is told not to send.
                parameters.encodings.get(0).active = track != null;
                sender.setParameters(parameters);
                return;
            }
            if (track == null) {
                return;
            }
            Quality quality = quality(line);
            for (RtpParameters.Encoding encoding : parameters.encodings) {
                encoding.maxBitrateBps = quality.bits;
                encoding.maxFramerate = quality.rate;
            }
            // Text on a screen must stay readable; a face must keep moving.
            parameters.degradationPreference = line == SCREEN ? RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION : RtpParameters.DegradationPreference.BALANCED;
            sender.setParameters(parameters);
        }

        void candidate(JSONObject body) {
            // Only private addresses are ever contacted, whatever the other side names.
            if (!(body.opt("line") instanceof Integer line) || line < 0 || line >= LINES || !(body.opt("candidate") instanceof String text)
                    || Protocol.privateHost(candidateHost(text)) == null) {
                return;
            }
            IceCandidate candidate = new IceCandidate("", line, text);
            if (ready) {
                connection.addIceCandidate(candidate);
            } else if (early.size() < MAX_EARLY_CANDIDATES) {
                early.add(candidate);
            }
        }

        private abstract class Described implements SdpObserver {
            @Override
            public void onCreateSuccess(SessionDescription description) {
            }

            @Override
            public void onSetSuccess() {
            }

            @Override
            public void onCreateFailure(String error) {
                failed(error);
            }

            @Override
            public void onSetFailure(String error) {
                failed(error);
            }

            private void failed(String error) {
                LimeLog.warning("Players: a connection could not be described: " + error);
                later(() -> reports.link(id, gen, LinkState.FAILED));
            }
        }

        // PeerConnection.Observer, on WebRTC's thread

        @Override
        public void onIceCandidate(IceCandidate candidate) {
            if (Protocol.privateHost(candidateHost(candidate.sdp)) != null) {
                JSONObject body = Protocol.object("line", candidate.sdpMLineIndex, "candidate", candidate.sdp);
                later(() -> reports.signal(id, "ice", gen, body));
            }
        }

        @Override
        public void onConnectionChange(PeerConnection.PeerConnectionState state) {
            LimeLog.info("Players: call connection " + gen + ": " + state);
            switch (state) {
                case CONNECTED -> later(() -> reports.link(id, gen, LinkState.CONNECTED));
                case FAILED -> later(() -> reports.link(id, gen, LinkState.FAILED));
                case DISCONNECTED -> later(() -> {
                    speech.stop();
                    reports.link(id, gen, LinkState.CONNECTING);
                });
                default -> {
                }
            }
        }

        @Override
        public void onSignalingChange(PeerConnection.SignalingState state) {
        }

        @Override
        public void onIceConnectionChange(PeerConnection.IceConnectionState state) {
        }

        @Override
        public void onIceConnectionReceivingChange(boolean receiving) {
        }

        @Override
        public void onIceGatheringChange(PeerConnection.IceGatheringState state) {
        }

        @Override
        public void onIceCandidatesRemoved(IceCandidate[] candidates) {
        }

        @Override
        public void onAddStream(MediaStream stream) {
        }

        @Override
        public void onRemoveStream(MediaStream stream) {
        }

        @Override
        public void onDataChannel(DataChannel channel) {
        }

        @Override
        public void onRenegotiationNeeded() {
        }

        @Override
        public void onAddTrack(RtpReceiver receiver, MediaStream[] streams) {
        }
    }

    // What is sent

    private void sendToAll() {
        for (Peer peer : peers.values()) {
            peer.send();
        }
    }

    @Override
    public void setMicrophone(boolean on) {
        if (factory == null || on == microphone) {
            return;
        }
        microphone = on;
        sendToAll();
        if (!on) {
            ownSpeech.stop();
        }
    }

    private void microphoneFailed() {
        if (microphone) {
            setMicrophone(false);
            loop.post(() -> reports.sourceEnded("voice", "failed"));
        }
    }

    /** A camera or a screen that is open now. */
    private final class Source {
        final VideoCapturer capturer;
        final SurfaceTextureHelper frames;
        final VideoSource source;
        final VideoTrack track;

        Source(VideoCapturer capturer, String kind) {
            this.capturer = capturer;
            frames = SurfaceTextureHelper.create("Players " + kind, egl.getEglBaseContext());
            source = factory.createVideoSource(capturer.isScreencast());
            capturer.initialize(frames, context, source.getCapturerObserver());
            track = factory.createVideoTrack(kind, source);
            Picture preview = new Picture(egl.getEglBaseContext());
            track.addSink(preview);
            reports.picture("", kind, preview);
        }

        void adapt(Quality quality) {
            // By pixels and in no aspect ratio of ours: a width and a height would cut the picture to their shape.
            int most = quality.side * quality.side * 3 / 4;
            source.adaptOutputFormat(VideoSource.AspectRatio.UNDEFINED, most, VideoSource.AspectRatio.UNDEFINED, most, quality.rate);
        }

        void close() {
            try {
                capturer.stopCapture();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            capturer.dispose();
            track.dispose();
            source.dispose();
            frames.dispose();
        }
    }

    /** Always null, for the field that held it. Whoever received it is told first: a track in use cannot go. */
    private Source close(Source source, String kind) {
        if (source != null) {
            source.close();
            reports.picture("", kind, null);
        }
        return null;
    }

    @Override
    public void setCamera(boolean on) {
        if (factory == null || on == (camera != null)) {
            return;
        }
        if (!on) {
            Source old = camera;
            camera = null;
            sendToAll();
            close(old, Picture.CAMERA);
            return;
        }
        Camera2Enumerator cameras = new Camera2Enumerator(context);
        String chosen = null;
        for (String name : cameras.getDeviceNames()) {
            if (chosen == null || cameras.isBackFacing(name) == backCamera && cameras.isBackFacing(chosen) != backCamera) {
                chosen = name;
            }
        }
        if (chosen == null) {
            loop.post(() -> reports.sourceEnded(Picture.CAMERA, "missing"));
            return;
        }
        Quality quality = quality(CAMERA);
        camera = new Source(cameras.createCapturer(chosen, new CameraEvents()), Picture.CAMERA);
        camera.capturer.startCapture(640, 480, 20);
        camera.adapt(quality);
        sendToAll();
    }

    /** Between the front and the back camera. */
    void switchCamera() {
        backCamera = !backCamera;
        if (camera != null) {
            ((CameraVideoCapturer) camera.capturer).switchCamera(null);
        }
    }

    private final class CameraEvents implements CameraVideoCapturer.CameraEventsHandler {
        private void ended(String reason) {
            loop.post(() -> {
                if (camera != null) {
                    setCamera(false);
                    reports.sourceEnded(Picture.CAMERA, reason);
                }
            });
        }

        @Override
        public void onCameraError(String error) {
            LimeLog.warning("Players: camera: " + error);
            ended("failed");
        }

        @Override
        public void onCameraDisconnected() {
            ended("closed");
        }

        @Override
        public void onCameraFreezed(String error) {
            ended("failed");
        }

        @Override
        public void onCameraOpening(String name) {
        }

        @Override
        public void onFirstFrameAvailable() {
        }

        @Override
        public void onCameraClosed() {
        }
    }

    // The screen

    private final class ScreenEvents extends MediaProjection.Callback implements DisplayManager.DisplayListener {
        @Override
        public void onStop() {
            loop.post(() -> {
                if (screen != null) {
                    stopScreen();
                    reports.sourceEnded(Picture.SCREEN, "closed");
                }
            });
        }

        /** Android 14 and later: the size of the one app, or of the whole screen, that is shown. */
        @Override
        public void onCapturedContentResize(int width, int height) {
            loop.post(() -> resize(width, height));
        }

        @Override
        public void onDisplayChanged(int display) {
            if (display == Display.DEFAULT_DISPLAY) {
                loop.post(() -> {
                    Point size = screenSize();
                    resize(size.x, size.y);
                });
            }
        }

        @Override
        public void onDisplayAdded(int display) {
        }

        @Override
        public void onDisplayRemoved(int display) {
        }
    }

    private ScreenEvents screenEvents;

    private Point screenSize() {
        Point size = new Point();
        context.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(size);
        return size;
    }

    private static Point fitted(int width, int height, int side) {
        double scale = Math.min(1, (double) side / Math.max(width, height));
        return new Point(Math.max(2, (int) (width * scale) & ~1), Math.max(2, (int) (height * scale) & ~1));
    }

    private void resize(int width, int height) {
        Point size = fitted(width, height, SCREEN_QUALITY[0].side);
        if (screen != null && !size.equals(captured)) { // a display also changes with every new refresh rate
            captured = size;
            screen.capturer.changeCaptureFormat(size.x, size.y, SCREEN_QUALITY[0].rate);
        }
    }

    /**
     * Starts capturing for this person's own preview; nobody receives it before {@link #setViewers}.
     * {@code consent} is what Android's own question returned, good for this one time, and the call's
     * service already says so in its notification.
     */
    void openScreen(Intent consent) {
        stopScreen();
        if (factory == null) {
            return;
        }
        screenEvents = new ScreenEvents();
        screen = new Source(new ScreenCapturerAndroid(consent, screenEvents), Picture.SCREEN);
        Point whole = screenSize(), size = fitted(whole.x, whole.y, SCREEN_QUALITY[0].side);
        captured = size;
        screen.capturer.startCapture(size.x, size.y, SCREEN_QUALITY[0].rate);
        screen.adapt(quality(SCREEN));
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            context.getSystemService(DisplayManager.class).registerDisplayListener(screenEvents, new Handler(Looper.getMainLooper()));
        }
    }

    @Override
    public void setViewers(Set<String> viewers) {
        this.viewers = new HashSet<>(viewers);
        sendToAll();
    }

    @Override
    public void stopScreen() {
        viewers = Set.of();
        Source old = screen;
        screen = null;
        if (old != null) {
            sendToAll();
            context.getSystemService(DisplayManager.class).unregisterDisplayListener(screenEvents);
            close(old, Picture.SCREEN);
        }
    }

    /** Which devices of this phone are open now. */
    Set<String> open() {
        Set<String> open = new HashSet<>();
        if (microphone) {
            open.add("voice");
        }
        if (camera != null) {
            open.add(Picture.CAMERA);
        }
        if (screen != null) {
            open.add(Picture.SCREEN);
        }
        return open;
    }
}
