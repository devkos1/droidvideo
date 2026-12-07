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
    private Thread discoveryResponder;
    private ScheduledFuture<?> discoveryTask;
    private PowerManager.WakeLock cpuLock;
    private WifiManager.WifiLock wifiLock;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private volatile boolean destroyed;
    private volatile long lastRemoteMs;
    private volatile Runnable quitListener;
    private volatile String lastPhase = "";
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
            engine.setVideoOnlyMode("off".equals(audioDevice));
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
                    if (engine != null) engine.setVideoOnlyMode(false);
                    if (engine != null && audio != null && lastPhase.equals("streaming")) {
                        try { audio.start(audioDevice, audioChannels, audioMode); } catch (Exception ignored) {}
                    }
                }
            }
        }
    }

    public IBinder onBind(Intent intent) { return binder; }

    public int onStartCommand(Intent intent, int flags, int id) {
        if (intent != null && ("STOP".equals(intent.getAction()) || "QUIT".equals(intent.getAction()))) {
            shutdownNow();
        }
        return START_NOT_STICKY;
    }

    void setQuitListener(Runnable listener) {
        this.quitListener = listener;
    }

    boolean isStreaming() {
        return "streaming".equals(lastPhase) || "starting".equals(lastPhase);
    }

    synchronized boolean isWifiEnabled() {
        return wifi != null;
    }

    void shutdownIfIdle() {
        if (isStreaming() || isWifiEnabled()) return;
        shutdownNow();
    }

    void shutdownNow() {
        worker.execute(() -> {
            try { if (engine != null) call("/stop", new JSONObject()); } catch (Exception ignored) {}
            synchronized (this) {
                closeWifi();
                updateLocks(false);
            }
            Runnable listener = quitListener;
            if (listener != null) listener.run();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        });
    }

    public void onTaskRemoved(Intent rootIntent) {
        if (!isStreaming()) shutdownNow();
        super.onTaskRemoved(rootIntent);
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
            engine.setVideoOnlyMode(userDisabledAudio);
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
        if (path.equals("/start") || path.equals("/stop") || path.equals("/status")) {
            String nextPhase = result.optString("phase");
            if (!nextPhase.isEmpty()) lastPhase = nextPhase;
        }
        if (path.equals("/start") || path.equals("/stop")) {
            synchronized (this) {
                if (!destroyed) {
                    boolean active = lastPhase.equals("starting") || lastPhase.equals("streaming");
                    updateLocks(active);
                    getSystemService(NotificationManager.class).notify(10, notification(active));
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

    private static final class LocalNet {
        final String ip;
        final InetAddress broadcast;
        final int ipv4Int;
        final int maskInt;
        LocalNet(String ip, InetAddress broadcast, int ipv4Int, int maskInt) {
            this.ip = ip; this.broadcast = broadcast; this.ipv4Int = ipv4Int; this.maskInt = maskInt;
        }
    }

    private static boolean isPrivateIpv4(Inet4Address addr) {
        byte[] b = addr.getAddress();
        int a = b[0] & 0xff, c = b[1] & 0xff;
        return a == 10 || (a == 192 && c == 168) || (a == 172 && c >= 16 && c <= 31);
    }

    private static int ipv4ToInt(byte[] b) {
        return ((b[0] & 0xff) << 24) | ((b[1] & 0xff) << 16) | ((b[2] & 0xff) << 8) | (b[3] & 0xff);
    }

    private static boolean isLocalLanInterface(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(java.util.Locale.ROOT);
        if (n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("pdp") || n.startsWith("wwan")
            || n.startsWith("clat") || n.startsWith("tun") || n.startsWith("tap") || n.startsWith("ppp")
            || n.startsWith("dummy") || n.equals("lo") || n.startsWith("sit") || n.startsWith("v4-")) {
            return false;
        }
        return n.startsWith("wlan") || n.startsWith("ap") || n.startsWith("softap") || n.startsWith("swlan")
            || n.startsWith("wifi") || n.startsWith("rndis") || n.startsWith("usb") || n.startsWith("ncm")
            || n.startsWith("eth") || n.startsWith("bt-pan");
    }

    private java.util.List<LocalNet> localNetworks() {
        java.util.List<LocalNet> result = new java.util.ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        // 1) Active Wi-Fi client network (if connected to a router / PC hotspot)
        try {
            ConnectivityManager manager = getSystemService(ConnectivityManager.class);
            if (manager != null) {
                for (Network network : manager.getAllNetworks()) {
                    NetworkCapabilities caps = manager.getNetworkCapabilities(network);
                    if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
                    LinkProperties props = manager.getLinkProperties(network);
                    if (props == null) continue;
                    for (LinkAddress a : props.getLinkAddresses()) {
                        if (a.getAddress() instanceof Inet4Address && !a.getAddress().isLoopbackAddress()) {
                            Inet4Address v4 = (Inet4Address) a.getAddress();
                            if (!isPrivateIpv4(v4)) continue;
                            String ip = v4.getHostAddress();
                            if (seen.add(ip)) {
                                int prefix = Math.max(0, Math.min(32, a.getPrefixLength()));
                                int mask = prefix == 0 ? 0 : (0xffffffff << (32 - prefix));
                                int addrInt = ipv4ToInt(v4.getAddress());
                                int bcastInt = (addrInt & mask) | ~mask;
                                InetAddress bcast = InetAddress.getByAddress(new byte[]{
                                    (byte) (bcastInt >>> 24), (byte) (bcastInt >>> 16), (byte) (bcastInt >>> 8), (byte) bcastInt
                                });
                                result.add(new LocalNet(ip, bcast, addrInt, mask));
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        // 2) Phone Mobile Hotspot (ap0 / swlan0 / wlan1 / softap0) & USB tethering (rndis0)
        try {
            java.util.Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback() || !isLocalLanInterface(ni.getName())) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (!(ia.getAddress() instanceof Inet4Address)) continue;
                    Inet4Address v4 = (Inet4Address) ia.getAddress();
                    if (v4.isLoopbackAddress() || !isPrivateIpv4(v4)) continue;
                    String ip = v4.getHostAddress();
                    if (seen.add(ip)) {
                        int prefix = Math.max(0, Math.min(32, ia.getNetworkPrefixLength()));
                        int mask = prefix == 0 ? 0 : (0xffffffff << (32 - prefix));
                        int addrInt = ipv4ToInt(v4.getAddress());
                        InetAddress bcast = ia.getBroadcast();
                        if (bcast == null) {
                            int bcastInt = (addrInt & mask) | ~mask;
                            bcast = InetAddress.getByAddress(new byte[]{
                                (byte) (bcastInt >>> 24), (byte) (bcastInt >>> 16), (byte) (bcastInt >>> 8), (byte) bcastInt
                            });
                        }
                        result.add(new LocalNet(ip, bcast, addrInt, mask));
                    }
                }
            }
        } catch (Exception ignored) {}
        return result;
    }

    private byte[] beaconBytes(WifiSecurity activeWifi, String ip) throws Exception {
        // Only public metadata (device name, local IP, certificate fingerprint) is sent; never the PIN or token.
        return new JSONObject()
            .put("app", "DroidVideo")
            .put("v", 1)
            .put("name", deviceName())
            .put("ip", ip)
            .put("port", 27188)
            .put("fp", activeWifi.fingerprint)
            .toString()
            .getBytes(StandardCharsets.UTF_8);
    }

    private void broadcastDiscovery(WifiSecurity activeWifi) {
        try {
            DatagramSocket sock = discoverySocket;
            if (activeWifi == null || sock == null || sock.isClosed()) return;
            java.util.List<LocalNet> nets = localNetworks();
            for (LocalNet net : nets) {
                byte[] payload = beaconBytes(activeWifi, net.ip);
                if (net.broadcast != null) {
                    try { sock.send(new DatagramPacket(payload, payload.length, net.broadcast, 27191)); } catch (Exception ignored) {}
                }
            }
            if (!nets.isEmpty()) {
                byte[] payload = beaconBytes(activeWifi, nets.get(0).ip);
                try { sock.send(new DatagramPacket(payload, payload.length, InetAddress.getByName("255.255.255.255"), 27191)); } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    private void listenDiscovery(DatagramSocket sock, WifiSecurity activeWifi) {
        byte[] buf = new byte[128];
        while (!sock.isClosed() && wifi == activeWifi) {
            try {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                sock.receive(packet);
                String msg = new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8);
                if (!"DroidVideoDiscover1".equals(msg)) continue;
                java.util.List<LocalNet> nets = localNetworks();
                if (nets.isEmpty()) continue;
                // Match the interface on the same subnet as the requesting PC (critical for dual Wi-Fi + Hotspot).
                String chosenIp = nets.get(0).ip;
                if (packet.getAddress() instanceof Inet4Address) {
                    int peerInt = ipv4ToInt(((Inet4Address) packet.getAddress()).getAddress());
                    for (LocalNet net : nets) {
                        if ((peerInt & net.maskInt) == (net.ipv4Int & net.maskInt)) { chosenIp = net.ip; break; }
                    }
                }
                byte[] reply = beaconBytes(activeWifi, chosenIp);
                sock.send(new DatagramPacket(reply, reply.length, packet.getSocketAddress()));
            } catch (Exception e) {
                if (sock.isClosed()) break;
            }
        }
    }

    synchronized JSONObject setWifi(boolean enable) throws Exception {
        closeWifi();
        if (enable) {
            String ip = wifiAddress();
            if (ip.isEmpty()) {
                throw new IllegalStateException(UiText.choose(this,
                    "Connect to Wi-Fi or turn on your phone's Mobile Hotspot first.",
                    "Előbb csatlakozz Wi-Fi-re, vagy kapcsold be a telefonos Mobil hotspotot."));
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
                try {
                    DatagramSocket boundSock = new DatagramSocket(null);
                    boundSock.setReuseAddress(true);
                    boundSock.setBroadcast(true);
                    boundSock.bind(new InetSocketAddress(27191));
                    discoverySocket = boundSock;
                    discoveryResponder = new Thread(() -> listenDiscovery(boundSock, next), "wifi-discovery");
                    discoveryResponder.setDaemon(true);
                    discoveryResponder.start();
                } catch (Exception e) {
                    discoverySocket = new DatagramSocket();
                    discoverySocket.setBroadcast(true);
                }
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
        java.util.List<LocalNet> nets = localNetworks();
        return nets.isEmpty() ? "" : nets.get(0).ip;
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
        discoveryResponder = null;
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
        PendingIntent quit = PendingIntent.getService(this, 1, new Intent(this, CameraService.class).setAction("QUIT"), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, "camera")
            : new Notification.Builder(this);
        String actionLabel = streaming
            ? UiText.choose(this, "Stop & quit", "Leállítás és kilépés")
            : UiText.choose(this, "Quit", "Kilépés");
        return builder
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("DroidVideo")
            .setContentText(streaming
                ? UiText.choose(this, "Camera is live · screen may be locked", "Kameraadás aktív · a kijelző lezárható")
                : UiText.choose(this, "Ready for USB / Wi-Fi", "USB / Wi-Fi kapcsolatra kész"))
            .setOngoing(streaming)
            .setContentIntent(open)
            .addAction(new Notification.Action.Builder(null, actionLabel, quit).build())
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
