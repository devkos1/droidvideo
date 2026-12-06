package hu.droidvideo;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.*;
import android.net.wifi.WifiManager;
import android.os.*;
import org.json.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;

/** Started while the Activity is visible; owns camera independently of its screen. */
public final class CameraService extends Service {
    final class LocalBinder extends Binder { CameraService service() { return CameraService.this; } }

    private final LocalBinder binder = new LocalBinder();
    CameraEngine engine;
    private AudioEngine audio;
    private String audioDevice = "off";
    private String audioMode = "voice";
    private int audioChannels = 1;
    private boolean userDisabledAudio = false;
    private ControlServer usbControl, wifiControl;
    private VideoServer wifiVideo;
    private WifiSecurity wifi;
    private DatagramSocket discoverySocket;
    private ScheduledFuture<?> discoveryTask;
    private PowerManager.WakeLock cpuLock;
    private WifiManager.WifiLock wifiLock;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private volatile boolean destroyed;
    private volatile long lastRemoteMs;
    private String lastPhase = "";
    volatile String startupError = "";

    public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel("camera", "DroidVideo camera", NotificationManager.IMPORTANCE_LOW));
        }
        Notification notification = notification(false);
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(10, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                | (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE : 0));
        } else if (Build.VERSION.SDK_INT >= 29) {
            startForeground(10, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        } else {
            startForeground(10, notification);
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            audioDevice = "default";
        }
        try {
            cpuLock = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DroidVideo:stream");
            cpuLock.setReferenceCounted(false);
            @SuppressWarnings("deprecation")
            int wifiMode = Build.VERSION.SDK_INT >= 29 ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
            wifiLock = getApplicationContext().getSystemService(WifiManager.class).createWifiLock(wifiMode, "DroidVideo:stream");
            wifiLock.setReferenceCounted(false);
            engine = new CameraEngine(this, null);
            audio = new AudioEngine(this, engine::publish);
            usbControl = new ControlServer(this::remoteCall);
            worker.scheduleWithFixedDelay(() -> {
                try {
                    JSONObject s = engine.call("/status", new JSONObject());
                    String phase = s.optString("phase");
                    boolean active = phase.equals("streaming") || phase.equals("starting");
                    if (!active && !audio.status().optString("phase").equals("off")) audio.close();
                    synchronized (this) { if (destroyed) return; updateLocks(active); }
                    if (!phase.equals(lastPhase)) {
                        lastPhase = phase;
                        getSystemService(NotificationManager.class).notify(10, notification(active));
                    }
                } catch (Exception ignored) {}
            }, 0, 1, TimeUnit.SECONDS);
        } catch (Exception e) {
            startupError = e.getMessage();
        }
    }

    void promoteMicrophone() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(10, notification(lastPhase.equals("streaming")),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            }
            synchronized (this) {
                if (!userDisabledAudio && "off".equals(audioDevice)) {
                    audioDevice = "default";
                    if (engine != null && audio != null && lastPhase.equals("streaming")) {
                        try { audio.start(audioDevice, audioChannels, audioMode); } catch (Exception ignored) {}
                    }
                }
            }
        }
    }

    public IBinder onBind(Intent intent) { return binder; }

    public int onStartCommand(Intent intent, int flags, int id) {
        if (intent != null && "STOP".equals(intent.getAction())) {
            worker.execute(() -> {
                try { call("/stop", new JSONObject()); synchronized (this) { closeWifi(); } } catch (Exception ignored) {}
            });
        }
        return START_NOT_STICKY;
    }

    private JSONObject remoteCall(String path, JSONObject body) throws Exception {
        lastRemoteMs = System.currentTimeMillis();
        return call(path, body);
    }

    synchronized JSONObject call(String path, JSONObject body) throws Exception {
        if (engine == null) throw new IllegalStateException(startupError);
        if (path.equals("/network")) return networkInfo();
        if (path.equals("/audio-inputs")) return new JSONObject().put("devices", audio.devices());
        if (path.equals("/audio")) {
            String next = body.has("device") ? body.getString("device") : audioDevice;
            int count = body.optInt("channels", audioChannels);
            String mode = body.optString("mode", audioMode);
            if (count != 1 && count != 2) throw new IllegalArgumentException("Invalid channel count");
            userDisabledAudio = "off".equals(next);
            if (engine.call("/status", new JSONObject()).optString("phase").equals("streaming")) {
                audio.start(next, count, mode);
            }
            audioDevice = next;
            audioChannels = count;
            audioMode = "studio".equals(mode) ? "studio" : "voice";
            return new JSONObject().put("device", audioDevice).put("channels", audioChannels).put("mode", audioMode);
        }
        if (path.equals("/start")) audio.close();
        JSONObject result = engine.call(path, body);
        if (path.equals("/start")) {
            if (!"off".equals(audioDevice) && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                try { audio.start(audioDevice, audioChannels, audioMode); } catch (Exception ignored) {}
            }
        }
        if (path.equals("/stop")) audio.close();
        result.put("audio", audio.status())
            .put("audioDevice", audioDevice)
            .put("audioChannels", audioChannels)
            .put("audioMode", audioMode);
        if (path.equals("/status")) {
            result.put("wifiEnabled", wifi != null);
            result.put("pcConnected", (System.currentTimeMillis() - lastRemoteMs) < 4000);
            result.put("deviceName", deviceName());
        }
        if (path.equals("/start") || path.equals("/stop")) {
            synchronized (this) {
                if (!destroyed) {
                    updateLocks(result.optString("phase").equals("starting") || result.optString("phase").equals("streaming"));
                }
            }
        }
        return result;
    }

    private String deviceName() {
        String brand = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim();
        String model = Build.MODEL == null ? "Android" : Build.MODEL.trim();
        if (!brand.isEmpty() && !model.toLowerCase(java.util.Locale.ROOT).startsWith(brand.toLowerCase(java.util.Locale.ROOT))) {
            return Character.toUpperCase(brand.charAt(0)) + brand.substring(1) + " " + model;
        }
        return model;
    }

    private void broadcastDiscovery(WifiSecurity activeWifi) {
        try {
            String ip = wifiAddress();
            if (ip.isEmpty() || activeWifi == null || discoverySocket == null || discoverySocket.isClosed()) return;
            // Only public metadata (device name, LAN IP, certificate fingerprint) is broadcast; never the PIN or token.
            byte[] payload = new JSONObject()
                .put("app", "DroidVideo")
                .put("v", 1)
                .put("name", deviceName())
                .put("ip", ip)
                .put("port", 27188)
                .put("fp", activeWifi.fingerprint)
                .toString()
                .getBytes(StandardCharsets.UTF_8);
            discoverySocket.send(new DatagramPacket(payload, payload.length, InetAddress.getByName("255.255.255.255"), 27191));
            // Also send to subnet broadcast if available (some routers ignore 255.255.255.255).
            String[] parts = ip.split("\\.");
            if (parts.length == 4) {
                InetAddress subnet = InetAddress.getByName(parts[0] + "." + parts[1] + "." + parts[2] + ".255");
                discoverySocket.send(new DatagramPacket(payload, payload.length, subnet, 27191));
            }
        } catch (Exception ignored) {}
    }

    synchronized JSONObject setWifi(boolean enable) throws Exception {
        closeWifi();
        if (enable) {
            String ip = wifiAddress();
            if (ip.isEmpty()) {
                throw new IllegalStateException(UiText.choose(this, "Connect the phone to Wi-Fi first.", "Előbb csatlakoztasd a telefont Wi-Fi-re."));
            }
            WifiSecurity next = new WifiSecurity();
            try {
                wifiControl = new ControlServer(this::remoteCall, next.listen(27188), next.token, params -> {
                    String nonce = params.optString("nonce", "");
                    String proof = params.optString("proof", "");
                    if (!next.verifyPin(nonce, proof)) return null;
                    lastRemoteMs = System.currentTimeMillis();
                    return new JSONObject().put("token", next.token).put("name", deviceName());
                });
                wifiVideo = new VideoServer(engine::requestKey, next.listen(27189), next.token);
                wifi = next;
                engine.setWifiVideo(wifiVideo);
                discoverySocket = new DatagramSocket();
                discoverySocket.setBroadcast(true);
                discoveryTask = worker.scheduleWithFixedDelay(() -> broadcastDiscovery(next), 0, 1500, TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                closeWifi();
                throw e;
            }
        }
        return networkInfo();
    }

    synchronized JSONObject networkInfo() throws Exception {
        String ip = wifiAddress();
        return new JSONObject()
            .put("enabled", wifi != null)
            .put("address", ip)
            .put("deviceName", deviceName())
            .put("pin", wifi != null ? wifi.pin() : "")
            .put("formattedPin", wifi != null ? wifi.formattedPin() : "")
            .put("pairingUrl", wifi != null && !ip.isEmpty() ? wifi.link(ip) : "");
    }

    String wifiAddress() {
        ConnectivityManager manager = getSystemService(ConnectivityManager.class);
        if (manager == null) return "";
        for (Network network : manager.getAllNetworks()) {
            NetworkCapabilities caps = manager.getNetworkCapabilities(network);
            if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
            LinkProperties props = manager.getLinkProperties(network);
            if (props == null) continue;
            for (LinkAddress a : props.getLinkAddresses()) {
                if (a.getAddress() instanceof Inet4Address && !a.getAddress().isLoopbackAddress()) {
                    return a.getAddress().getHostAddress();
                }
            }
        }
        return "";
    }

    private void updateLocks(boolean active) {
        if (cpuLock != null) {
            if (active && !cpuLock.isHeld()) cpuLock.acquire();
            else if (!active && cpuLock.isHeld()) cpuLock.release();
        }
        if (wifiLock != null) {
            if (active && wifi != null && !wifiLock.isHeld()) wifiLock.acquire();
            else if ((!active || wifi == null) && wifiLock.isHeld()) wifiLock.release();
        }
    }

    private void closeWifi() {
        if (discoveryTask != null) { discoveryTask.cancel(true); discoveryTask = null; }
        if (discoverySocket != null) { try { discoverySocket.close(); } catch (Exception ignored) {} discoverySocket = null; }
        if (engine != null) engine.setWifiVideo(null);
        if (wifiControl != null) wifiControl.close();
        if (wifiVideo != null) wifiVideo.close();
        wifiControl = null;
        wifiVideo = null;
        wifi = null;
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
    }

    @SuppressWarnings("deprecation")
    private Notification notification(boolean streaming) {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, CameraService.class).setAction("STOP"), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, "camera")
            : new Notification.Builder(this);
        return builder
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("DroidVideo")
            .setContentText(streaming
                ? UiText.choose(this, "Camera is live · screen may be locked", "Kameraadás aktív · a kijelző lezárható")
                : UiText.choose(this, "Ready for USB / Wi-Fi", "USB / Wi-Fi kapcsolatra kész"))
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(new Notification.Action.Builder(null, UiText.choose(this, "Stop stream", "Adás leállítása"), stop).build())
            .build();
    }

    public void onDestroy() {
        synchronized (this) { destroyed = true; closeWifi(); updateLocks(false); }
        worker.shutdownNow();
        if (usbControl != null) usbControl.close();
        if (audio != null) audio.close();
        if (engine != null) engine.close();
        super.onDestroy();
    }
}
