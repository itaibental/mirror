package com.phonemirror;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.media.projection.MediaProjection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Base64;
import android.view.WindowManager;
import android.widget.Toast;

import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;
import org.json.JSONException;
import org.json.JSONObject;
import org.webrtc.*;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Captures the screen and streams it over WebRTC to the computer whose QR was scanned. */
public class MirrorService extends Service {
    private static final String BROKER = "wss://0.peerjs.com/peerjs?key=peerjs&version=1.5.4";
    private static final String STOP = "com.phonemirror.STOP";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable giveUp = () -> fail("לא התקבלה תשובה מהמחשב");

    private String hostId;
    private byte[] secret;
    private boolean started, destroyed, offerSent, answered;

    private EglBase egl;
    private PeerConnectionFactory factory;
    private PeerConnection peer;
    private DataChannel channel;
    private ScreenCapturerAndroid capturer;
    private SurfaceTextureHelper surfaceHelper;
    private VideoSource source;
    private VideoTrack track;
    private WebSocketClient socket;
    private PowerManager.WakeLock wakeLock;
    private DisplayManager.DisplayListener displayListener;
    private int width, height;

    private final Runnable heartbeat = new Runnable() {
        @Override
        public void run() {
            if (socket != null && socket.isOpen()) socket.send("{\"type\":\"HEARTBEAT\"}");
            main.postDelayed(this, 5000);
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (started) return START_NOT_STICKY;
        started = true;
        // Android 14+ requires the foreground service to be running before the capture starts.
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        try {
            hostId = intent.getStringExtra("host");
            secret = Base64.decode(intent.getStringExtra("secret"), Base64.URL_SAFE);
            startCapture(intent.getParcelableExtra("result"));
            createPeer();
            connectBroker();
            keepScreenOn();
            main.postDelayed(giveUp, 30000);
        } catch (Exception e) {
            fail("השיקוף לא התחיל: " + e.getMessage());
        }
        return START_NOT_STICKY;
    }

    private Notification notification() {
        NotificationChannel c = new NotificationChannel("mirror", "שיקוף", NotificationManager.IMPORTANCE_LOW);
        getSystemService(NotificationManager.class).createNotificationChannel(c);
        PendingIntent stop = PendingIntent.getService(this, 0,
                new Intent(this, MirrorService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, "mirror")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("המסך משתקף למחשב")
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "הפסקה", stop).build())
                .build();
    }

    /** Scales the screen so the long side is at most 1920 pixels, with even dimensions. */
    private int[] captureSize() {
        Rect r = getSystemService(WindowManager.class).getMaximumWindowMetrics().getBounds();
        float s = Math.min(1f, 1920f / Math.max(r.width(), r.height()));
        return new int[]{Math.round(r.width() * s) & ~1, Math.round(r.height() * s) & ~1};
    }

    private void startCapture(Intent permission) {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions
                .builder(getApplicationContext()).createInitializationOptions());
        egl = EglBase.create();
        factory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(new DefaultVideoEncoderFactory(egl.getEglBaseContext(), true, true))
                .setVideoDecoderFactory(new DefaultVideoDecoderFactory(egl.getEglBaseContext()))
                .createPeerConnectionFactory();
        surfaceHelper = SurfaceTextureHelper.create("capture", egl.getEglBaseContext());
        source = factory.createVideoSource(true);
        capturer = new ScreenCapturerAndroid(permission, new MediaProjection.Callback() {
            @Override
            public void onStop() {
                main.post(() -> stopSelf());
            }
        });
        capturer.initialize(surfaceHelper, getApplicationContext(), source.getCapturerObserver());
        int[] size = captureSize();
        width = size[0];
        height = size[1];
        capturer.startCapture(width, height, 30);
        track = factory.createVideoTrack("screen", source);

        displayListener = new DisplayManager.DisplayListener() {
            public void onDisplayAdded(int id) {}
            public void onDisplayRemoved(int id) {}
            public void onDisplayChanged(int id) {
                int[] now = captureSize();
                if (capturer != null && (now[0] != width || now[1] != height)) {
                    width = now[0];
                    height = now[1];
                    capturer.changeCaptureFormat(width, height, 30);
                }
            }
        };
        getSystemService(DisplayManager.class).registerDisplayListener(displayListener, main);
    }

    private void createPeer() {
        PeerConnection.RTCConfiguration config = new PeerConnection.RTCConfiguration(Collections.singletonList(
                PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()));
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        peer = factory.createPeerConnection(config, new PeerConnection.Observer() {
            public void onSignalingChange(PeerConnection.SignalingState s) {}
            public void onIceConnectionReceivingChange(boolean receiving) {}
            public void onIceCandidate(IceCandidate candidate) {}
            public void onIceCandidatesRemoved(IceCandidate[] candidates) {}
            public void onAddStream(MediaStream stream) {}
            public void onRemoveStream(MediaStream stream) {}
            public void onDataChannel(DataChannel dc) {}
            public void onRenegotiationNeeded() {}
            public void onIceGatheringChange(PeerConnection.IceGatheringState s) {
                if (s == PeerConnection.IceGatheringState.COMPLETE) main.post(() -> sendOffer());
            }
            public void onIceConnectionChange(PeerConnection.IceConnectionState s) {
                main.post(() -> {
                    if (destroyed) return;
                    main.removeCallbacks(giveUp);
                    if (s == PeerConnection.IceConnectionState.FAILED) {
                        fail("החיבור נכשל. בדקו שהטלפון והמחשב מחוברים לאותו נתב");
                    } else if (s == PeerConnection.IceConnectionState.DISCONNECTED) {
                        main.postDelayed(giveUp, 10000);
                    }
                });
            }
        });
        peer.addTrack(track, Collections.singletonList("phone"));

        channel = peer.createDataChannel("ctl", new DataChannel.Init());
        channel.registerObserver(new DataChannel.Observer() {
            public void onBufferedAmountChange(long previous) {}
            public void onStateChange() {
                main.post(() -> {
                    if (destroyed || channel == null) return;
                    if (channel.state() == DataChannel.State.OPEN) sendStatus();
                    if (channel.state() == DataChannel.State.CLOSED) stopSelf();
                });
            }
            public void onMessage(DataChannel.Buffer buffer) {
                byte[] bytes = new byte[buffer.data.remaining()];
                buffer.data.get(bytes);
                main.post(() -> onCommand(new String(bytes, StandardCharsets.UTF_8)));
            }
        });
    }

    private void connectBroker() {
        String id = "pm-" + UUID.randomUUID().toString().replace("-", "");
        socket = new WebSocketClient(URI.create(BROKER + "&id=" + id + "&token=" + UUID.randomUUID())) {
            public void onOpen(ServerHandshake handshake) {}
            public void onMessage(String message) {
                main.post(() -> onSignal(message));
            }
            public void onClose(int code, String reason, boolean remote) {
                main.post(() -> {
                    if (!destroyed && !answered) fail("אין חיבור לשרת התיווך");
                });
            }
            public void onError(Exception e) {}
        };
        socket.connect();
        main.post(heartbeat);
    }

    private void onSignal(String message) {
        if (destroyed) return;
        try {
            JSONObject m = new JSONObject(message);
            String type = m.optString("type");
            if (type.equals("OPEN")) {
                peer.createOffer(new Sdp() {
                    @Override
                    public void onCreateSuccess(SessionDescription offer) {
                        main.post(() -> {
                            if (destroyed) return;
                            peer.setLocalDescription(new Sdp(), offer);
                            main.postDelayed(() -> sendOffer(), 3000);
                        });
                    }
                }, new MediaConstraints());
            } else if (type.equals("ANSWER") && !answered && hostId.equals(m.optString("src"))) {
                JSONObject payload = m.getJSONObject("payload");
                String sdp = payload.getString("sdp");
                byte[] mac = Base64.decode(payload.getString("mac"), Base64.URL_SAFE);
                if (!MessageDigest.isEqual(mac, hmac("answer|" + sdp))) return;
                answered = true;
                peer.setRemoteDescription(new Sdp(),
                        new SessionDescription(SessionDescription.Type.ANSWER, sdp));
                for (RtpSender sender : peer.getSenders()) {
                    RtpParameters p = sender.getParameters();
                    p.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION;
                    for (RtpParameters.Encoding e : p.encodings) e.maxBitrateBps = 8_000_000;
                    sender.setParameters(p);
                }
            } else if (type.equals("EXPIRE")) {
                fail("המחשב לא נמצא. רעננו את האתר וסרקו שוב");
            }
        } catch (Exception e) {
            fail("שגיאת חיבור: " + e.getMessage());
        }
    }

    private void sendOffer() {
        if (destroyed || offerSent || peer.getLocalDescription() == null || !socket.isOpen()) return;
        offerSent = true;
        try {
            String sdp = peer.getLocalDescription().description;
            String mac = Base64.encodeToString(hmac("offer|" + sdp),
                    Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            socket.send(new JSONObject()
                    .put("type", "OFFER")
                    .put("dst", hostId)
                    .put("payload", new JSONObject().put("sdp", sdp).put("mac", mac))
                    .toString());
        } catch (Exception e) {
            fail("שגיאת חיבור: " + e.getMessage());
        }
    }

    private byte[] hmac(String text) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        return mac.doFinal(text.getBytes(StandardCharsets.UTF_8));
    }

    private void onCommand(String text) {
        if (destroyed) return;
        try {
            JSONObject m = new JSONObject(text);
            if (m.optString("t").equals("bye")) {
                stopSelf();
                return;
            }
            ControlService control = ControlService.instance;
            if (control == null) {
                sendStatus();
                return;
            }
            String problem = control.run(m);
            if (problem != null) send(new JSONObject().put("t", "note").put("s", problem));
        } catch (JSONException ignored) {
            // Malformed command: skip it.
        }
    }

    private void sendStatus() {
        try {
            send(new JSONObject().put("t", "status").put("control", ControlService.instance != null));
        } catch (JSONException ignored) {
        }
    }

    private void send(JSONObject m) {
        if (channel != null && channel.state() == DataChannel.State.OPEN) {
            channel.send(new DataChannel.Buffer(
                    ByteBuffer.wrap(m.toString().getBytes(StandardCharsets.UTF_8)), false));
        }
    }

    @SuppressWarnings("deprecation")
    private void keepScreenOn() {
        wakeLock = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "phonemirror:screen");
        wakeLock.acquire(2 * 60 * 60 * 1000L);
    }

    private void fail(String message) {
        if (destroyed) return;
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        stopSelf();
    }

    @Override
    public void onDestroy() {
        try {
            send(new JSONObject().put("t", "bye"));
        } catch (JSONException ignored) {
        }
        destroyed = true;
        main.removeCallbacksAndMessages(null);
        if (displayListener != null) {
            getSystemService(DisplayManager.class).unregisterDisplayListener(displayListener);
        }
        if (socket != null) socket.close();
        if (capturer != null) {
            capturer.stopCapture();
            capturer.dispose();
            capturer = null;
        }
        if (channel != null) {
            channel.unregisterObserver();
            channel.close();
            channel.dispose();
            channel = null;
        }
        if (peer != null) peer.dispose(); // also disposes the video track
        if (source != null) source.dispose();
        if (factory != null) factory.dispose();
        if (surfaceHelper != null) surfaceHelper.dispose();
        if (egl != null) egl.release();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    private static class Sdp implements SdpObserver {
        public void onCreateSuccess(SessionDescription description) {}
        public void onSetSuccess() {}
        public void onCreateFailure(String error) {}
        public void onSetFailure(String error) {}
    }
}
