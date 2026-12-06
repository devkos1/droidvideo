package hu.droidvideo;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.*;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
import android.os.Build;
import org.json.*;
import java.nio.ByteBuffer;

/** Microphone -> 48 kHz AAC-LC/ADTS using the video's monotonic time base. */
final class AudioEngine implements AutoCloseable {
    interface Sink { void send(int flags, long timestamp, byte[] bytes); }

    private final Context context;
    private final Sink sink;
    private volatile boolean running;
    private Thread thread;
    private volatile AudioRecord recorder;
    private volatile String error = "", device = "off", routed = "", phase = "off", audioMode = "voice";
    private volatile int channels = 1;
    private volatile float level = 0f;

    AudioEngine(Context context, Sink sink) {
        this.context = context;
        this.sink = sink;
    }

    JSONArray devices() throws Exception {
        JSONArray result = new JSONArray()
            .put(new JSONObject().put("id", "off").put("label", "Off"))
            .put(new JSONObject().put("id", "default").put("label", "System default microphone"));
        AudioManager manager = context.getSystemService(AudioManager.class);
        if (manager != null) {
            for (AudioDeviceInfo info : manager.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
                result.put(new JSONObject()
                    .put("id", String.valueOf(info.getId()))
                    .put("label", info.getProductName() + " · " + deviceType(info.getType()))
                    .put("type", info.getType()));
            }
        }
        return result;
    }

    private String deviceType(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_MIC:
                return UiText.choose(context, "Built-in microphone", "Beépített mikrofon");
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                return UiText.choose(context, "Wired headset", "Vezetékes headset");
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_ACCESSORY:
            case 22: // AudioDeviceInfo.TYPE_USB_HEADSET (API 26)
                return "USB";
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
            case 26: // AudioDeviceInfo.TYPE_BLE_HEADSET (API 31)
                return "Bluetooth";
            default:
                return UiText.choose(context, "Input ", "Bemenet ") + type;
        }
    }

    synchronized void start(String id, int count) throws Exception {
        start(id, count, audioMode);
    }

    synchronized void start(String id, int count, String mode) throws Exception {
        close();
        error = "";
        if (thread != null && thread.isAlive()) {
            throw new IllegalStateException(UiText.choose(context, "Microphone is still stopping. Try again.", "A mikrofon még áll le. Próbáld újra."));
        }
        String normalizedMode = "studio".equals(mode) ? "studio" : "voice";
        audioMode = normalizedMode;
        if (id.equals("off")) return;
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw new IllegalStateException(UiText.choose(context, "Microphone permission is required on the phone.", "Engedélyezd a mikrofont a telefonon."));
        }
        if (count != 1 && count != 2) throw new IllegalArgumentException("Select mono or stereo.");
        AudioDeviceInfo selected = null;
        if (!id.equals("default")) {
            AudioManager manager = context.getSystemService(AudioManager.class);
            if (manager != null) {
                for (AudioDeviceInfo info : manager.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
                    if (String.valueOf(info.getId()).equals(id)) selected = info;
                }
            }
            if (selected == null) {
                throw new IllegalArgumentException(UiText.choose(context, "Microphone disconnected. Refresh the input list.", "A mikrofon leválasztódott. Frissítsd a listát."));
            }
        }
        channels = count;
        device = id;
        phase = "starting";
        running = true;
        final AudioDeviceInfo target = selected;
        final String runMode = normalizedMode;
        thread = new Thread(() -> capture(target, runMode), "microphone-aac");
        thread.start();
    }

    private int chooseAudioSource(String mode) {
        if ("studio".equals(mode)) {
            AudioManager am = context.getSystemService(AudioManager.class);
            if (am != null && "true".equals(am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED))) {
                return MediaRecorder.AudioSource.UNPROCESSED;
            }
            return MediaRecorder.AudioSource.CAMCORDER;
        }
        return MediaRecorder.AudioSource.MIC;
    }

    private AudioRecord buildRecorder(int source, int ch) {
        int mask = ch == 1 ? AudioFormat.CHANNEL_IN_MONO : AudioFormat.CHANNEL_IN_STEREO;
        int minSize = AudioRecord.getMinBufferSize(48000, mask, AudioFormat.ENCODING_PCM_16BIT);
        if (minSize <= 0) return null;
        AudioFormat pcm = new AudioFormat.Builder()
            .setSampleRate(48000)
            .setChannelMask(mask)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build();
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw new SecurityException("Microphone permission required");
        }
        AudioRecord local = new AudioRecord.Builder()
            .setAudioSource(source)
            .setAudioFormat(pcm)
            .setBufferSizeInBytes(Math.max(minSize * 2, 16384))
            .build();
        if (local.getState() != AudioRecord.STATE_INITIALIZED) {
            local.release();
            return null;
        }
        return local;
    }

    private void capture(AudioDeviceInfo target, String mode) {
        MediaCodec codec = null;
        NoiseSuppressor ns = null;
        AutomaticGainControl agc = null;
        try {
            int source = chooseAudioSource(mode);
            int actualChannels = channels;
            AudioRecord local = buildRecorder(source, actualChannels);
            if (local == null && source != MediaRecorder.AudioSource.MIC) {
                local = buildRecorder(MediaRecorder.AudioSource.MIC, actualChannels);
            }
            // Some older Android phones only expose mono capture at 48 kHz; fall back cleanly.
            if (local == null && actualChannels == 2) {
                actualChannels = 1;
                channels = 1;
                local = buildRecorder(MediaRecorder.AudioSource.MIC, 1);
            }
            if (local == null) {
                throw new IllegalStateException(UiText.choose(context, "Selected microphone format is not supported.", "A kiválasztott mikrofonformátum nem támogatott."));
            }
            recorder = local;
            if (target != null && !local.setPreferredDevice(target)) {
                throw new IllegalStateException(UiText.choose(context, "Android refused the selected microphone.", "Az Android elutasította a kiválasztott mikrofont."));
            }
            if ("voice".equals(mode)) {
                try {
                    if (NoiseSuppressor.isAvailable()) {
                        ns = NoiseSuppressor.create(local.getAudioSessionId());
                        if (ns != null) ns.setEnabled(true);
                    }
                } catch (Exception ignored) {}
                try {
                    if (AutomaticGainControl.isAvailable()) {
                        agc = AutomaticGainControl.create(local.getAudioSessionId());
                        if (agc != null) agc.setEnabled(true);
                    }
                } catch (Exception ignored) {}
            }
            codec = MediaCodec.createEncoderByType("audio/mp4a-latm");
            MediaFormat format = MediaFormat.createAudioFormat("audio/mp4a-latm", 48000, actualChannels);
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            // High-quality 48 kHz AAC-LC: 128 kbps mono / 192 kbps stereo.
            format.setInteger(MediaFormat.KEY_BIT_RATE, actualChannels == 1 ? 128000 : 192000);
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            local.startRecording();
            if (local.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IllegalStateException(UiText.choose(context, "Microphone is unavailable.", "A mikrofon nem elérhető."));
            }
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            byte[] data = new byte[4096];
            long frames = 0, base = 0;
            boolean checked = false;
            float smoothed = 0f;
            while (running) {
                int input = codec.dequeueInputBuffer(10000);
                if (input >= 0) {
                    ByteBuffer buffer = codec.getInputBuffer(input);
                    int n = local.read(data, 0, Math.min(data.length, buffer.remaining()), AudioRecord.READ_BLOCKING);
                    if (n < 0) throw new IllegalStateException("Audio capture failed: " + n);
                    if (n > 0) {
                        // Compute lightweight peak/RMS meter directly from PCM16LE bytes.
                        long sumSq = 0;
                        int samples = n / 2;
                        for (int i = 0; i + 1 < n; i += 2) {
                            short s = (short) ((data[i] & 0xff) | (data[i + 1] << 8));
                            sumSq += (long) s * s;
                        }
                        float rms = samples > 0 ? (float) Math.sqrt(sumSq / (double) samples) / 32768f : 0f;
                        // Perceptual scaling so normal speech spans ~20%..80% of the meter cleanly.
                        float mapped = Math.min(1f, (float) Math.sqrt(Math.min(1f, rms * 4.0f)));
                        smoothed = mapped > smoothed ? smoothed * 0.35f + mapped * 0.65f : smoothed * 0.80f + mapped * 0.20f;
                        level = smoothed;

                        if (!checked) {
                            AudioDeviceInfo actual = local.getRoutedDevice();
                            if (actual != null) {
                                routed = actual.getProductName().toString();
                                if (target != null && actual.getId() != target.getId()) {
                                    throw new IllegalStateException(UiText.choose(context,
                                        "Android selected a different microphone. Choose System default or reconnect the input.",
                                        "Az Android másik mikrofont választott. Válaszd az Alapértelmezett mikrofont."));
                                }
                            }
                            base = android.os.SystemClock.elapsedRealtimeNanos() / 1000 - n / (actualChannels * 2) * 1000000L / 48000;
                            checked = true;
                            phase = "recording";
                        }
                        AudioTimestamp timestamp = new AudioTimestamp();
                        if (local.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS) {
                            base = timestamp.nanoTime / 1000 - timestamp.framePosition * 1000000L / 48000;
                        }
                        buffer.put(data, 0, n);
                        codec.queueInputBuffer(input, 0, n, base + frames * 1000000L / 48000, 0);
                        frames += n / (actualChannels * 2);
                    } else {
                        codec.queueInputBuffer(input, 0, 0, System.nanoTime() / 1000, 0);
                    }
                }
                for (int index; (index = codec.dequeueOutputBuffer(info, 0)) >= 0; ) {
                    if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        ByteBuffer buffer = codec.getOutputBuffer(index);
                        buffer.position(info.offset);
                        buffer.limit(info.offset + info.size);
                        byte[] packet = new byte[info.size + 7];
                        int length = packet.length;
                        packet[0] = (byte) 0xff;
                        packet[1] = (byte) 0xf1;
                        packet[2] = (byte) ((1 << 6) | (3 << 2) | (actualChannels >> 2));
                        packet[3] = (byte) (((actualChannels & 3) << 6) | (length >> 11));
                        packet[4] = (byte) (length >> 3);
                        packet[5] = (byte) (((length & 7) << 5) | 0x1f);
                        packet[6] = (byte) 0xfc;
                        buffer.get(packet, 7, info.size);
                        sink.send(3, info.presentationTimeUs, packet);
                    }
                    codec.releaseOutputBuffer(index, false);
                }
            }
        } catch (Exception e) {
            if (running) {
                error = e.getMessage() == null ? e.toString() : e.getMessage();
                phase = "error";
            }
        } finally {
            level = 0f;
            if (ns != null) try { ns.release(); } catch (Exception ignored) {}
            if (agc != null) try { agc.release(); } catch (Exception ignored) {}
            AudioRecord local = recorder;
            recorder = null;
            if (local != null) {
                try { local.stop(); } catch (Exception ignored) {}
                local.release();
            }
            if (codec != null) {
                try { codec.stop(); } catch (Exception ignored) {}
                codec.release();
            }
            running = false;
            if (!phase.equals("error")) phase = "off";
        }
    }

    JSONObject status() throws Exception {
        return new JSONObject()
            .put("phase", phase)
            .put("device", device)
            .put("channels", channels)
            .put("mode", audioMode)
            .put("level", Math.round(level * 100.0) / 100.0)
            .put("routed", routed)
            .put("error", error);
    }

    public synchronized void close() {
        running = false;
        level = 0f;
        AudioRecord local = recorder;
        if (local != null) try { local.stop(); } catch (Exception ignored) {}
        if (thread != null) try { thread.join(3000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        if (thread != null && !thread.isAlive()) thread = null;
        device = "off";
        phase = "off";
        routed = "";
    }
}
