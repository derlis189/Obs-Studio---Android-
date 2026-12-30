// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.content.Context;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioPlaybackConfiguration;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.util.Log;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

final class AudioCaptureController {
    private final Context context;
    private final int kind;
    private final MediaProjection projection;
    private final String preferredDeviceSpec;
    private final String baseDeviceSpec;
    private final int requestedMode;     // 0=auto, 1=MIC, 2=UNPROCESSED, 3=VOICE_COMM, 4=CAMCORDER
    private final int requestedChannels; // 0=auto, 1=mono, 2=stereo
    private final int playbackUsageMask; // bit0=MEDIA, bit1=GAME, bit2=UNKNOWN
    private final boolean playbackMono;
    private final boolean playbackExcludeSelf;
    private final Runnable failure;
    private volatile boolean running;
    private AudioRecord recorder;
    private Thread thread;
    private BluetoothMicRoute bluetoothRoute;
    private final Object lifecycle = new Object();
    private static final java.util.concurrent.ExecutorService AUDIO_START_EXECUTOR =
        IdleWorkers.pool(2, r -> {
            Thread t = new Thread(r, "OBS-AudioStart");
            t.setDaemon(true);
            return t;
        });
    private static final java.util.concurrent.ConcurrentHashMap<String, String> ACTIVE_MIC_STATUS =
        new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile boolean sPlaybackCaptureActive = false;
    private static volatile boolean sPlaybackCaptureSilenced = false;
    private static volatile String sPlaybackBlockedSource = "";
    private static volatile boolean sPlaybackMissingRecordAudio = false;
    private static volatile int sPlaybackSampleRate = 0;
    private static volatile int sPlaybackOutChannels = 0;
    private static volatile int sPlaybackUsageMask = 7;

    static boolean isPlaybackCaptureActive() { return sPlaybackCaptureActive; }
    static boolean isPlaybackCaptureSilenced() { return sPlaybackCaptureActive && sPlaybackCaptureSilenced; }
    static String playbackBlockedSource() { return isPlaybackCaptureSilenced() ? sPlaybackBlockedSource : ""; }
    static boolean isPlaybackMissingRecordAudio() { return sPlaybackMissingRecordAudio; }

    static String normalizePlaybackSpec(String spec) {
        int mask = parsePlaybackUsageMask(spec);
        boolean mono = parsePlaybackMono(spec);
        boolean excludeSelf = parsePlaybackExcludeSelf(spec);
        return mask + ":" + (mono ? "1" : "0") + ":" + (excludeSelf ? "1" : "0");
    }

    static int parsePlaybackUsageMask(String spec) {
        if (spec == null || spec.isEmpty() || "default".equals(spec)) return 7;
        String[] parts = spec.split(":", 3);
        try {
            int mask = Integer.parseInt(parts[0].trim()) & 7;
            return mask != 0 ? mask : 7;
        } catch (NumberFormatException ignored) {
            return 7;
        }
    }

    static boolean parsePlaybackMono(String spec) {
        if (spec == null || spec.isEmpty() || "default".equals(spec)) return false;
        String[] parts = spec.split(":", 3);
        return parts.length >= 2 && "1".equals(parts[1].trim());
    }

    static boolean parsePlaybackExcludeSelf(String spec) {
        if (spec == null || spec.isEmpty() || "default".equals(spec)) return true;
        String[] parts = spec.split(":", 3);
        return parts.length < 3 || !"0".equals(parts[2].trim());
    }

    private static String playbackUsageLabel(Context ctx, int mask) {
        if (mask == 1) {
            return ObsLanguage.t(ctx, "Solo multimedia", "Somente mídia", "Media only");
        }
        if ((mask & 1) == 0 && (mask & 2) != 0) {
            return ObsLanguage.t(ctx, "Solo juegos", "Somente jogos", "Games only");
        }
        return ObsLanguage.t(ctx, "Multimedia + Juegos", "Mídia + Jogos", "Media + Games");
    }

    static String playbackActiveSummary(Context ctx) {
        if (!sPlaybackCaptureActive) return "";
        if (sPlaybackCaptureSilenced) {
            String src = sPlaybackBlockedSource != null ? sPlaybackBlockedSource.trim() : "";
            if (!src.isEmpty()) {
                return ObsLanguage.t(ctx,
                    "Silenciado por Android (" + src + ") · La app bloquea captura de audio interno.",
                    "Silenciado pelo Android (" + src + ") · O app bloqueia captura de áudio interno.",
                    "Silenced by Android (" + src + ") · App blocks internal audio capture.");
            }
            return ObsLanguage.t(ctx,
                "Silenciado por Android · La app abierta bloquea captura de audio interno.",
                "Silenciado pelo Android · O app aberto bloqueia captura de áudio interno.",
                "Silenced by Android · Active app blocks internal audio capture.");
        }
        int sr = sPlaybackSampleRate > 0 ? sPlaybackSampleRate : 48000;
        String ch = sPlaybackOutChannels == 1
            ? ObsLanguage.t(ctx, "Mono", "Mono", "Mono")
            : ObsLanguage.t(ctx, "Estéreo", "Estéreo", "Stereo");
        return ObsLanguage.t(ctx, "Activo", "Ativo", "Active")
            + " · " + sr + " Hz · " + ch + " · " + playbackUsageLabel(ctx, sPlaybackUsageMask);
    }

    static String statusDescription(String spec) {
        Context ctx = ObsHost.getAppContext();
        String key = (spec == null || spec.isEmpty()) ? "default" : spec;
        String live = ACTIVE_MIC_STATUS.get(key);
        if (live != null && !live.isEmpty()) return live;
        if (CaptureService.microphoneActive && !ACTIVE_MIC_STATUS.isEmpty()) {
            String base = stripSpecSuffix(key);
            for (java.util.Map.Entry<String, String> e : ACTIVE_MIC_STATUS.entrySet()) {
                if (stripSpecSuffix(e.getKey()).equals(base)) return e.getValue();
            }
        }
        return CaptureService.microphoneActive
            ? ObsLanguage.t(ctx,
                "Micrófono inactivo para esta configuración · Verifica dispositivo o pulsa Reconectar.",
                "Microfone inativo para esta configuração · Verifique o dispositivo ou toque em Reconectar.",
                "Microphone inactive for this setup · Check device or tap Reconnect.")
            : ObsLanguage.t(ctx,
                "Detenido · Activa 'Captura activa' o verifica el permiso de micrófono.",
                "Parado · Ative 'Captura ativa' ou verifique a permissão de microfone.",
                "Stopped · Enable 'Capture active' or check microphone permission.");
    }

    static String stripSpecSuffix(String spec) {
        if (spec == null || spec.isEmpty()) return "default";
        int hash = spec.indexOf('#');
        String base = hash >= 0 ? spec.substring(0, hash) : spec;
        return base.isEmpty() ? "default" : base;
    }

    private static int parseModeFromSpec(String spec) {
        if (spec == null) return 0;
        int hash = spec.indexOf('#');
        if (hash < 0 || hash + 1 >= spec.length()) return 0;
        String[] parts = spec.substring(hash + 1).split(":", 2);
        try { int v = Integer.parseInt(parts[0]); return (v >= 0 && v <= 4) ? v : 0; }
        catch (NumberFormatException ignored) { return 0; }
    }

    private static int parseChannelsFromSpec(String spec) {
        if (spec == null) return 0;
        int hash = spec.indexOf('#');
        if (hash < 0 || hash + 1 >= spec.length()) return 0;
        String[] parts = spec.substring(hash + 1).split(":", 2);
        if (parts.length < 2) return 0;
        try { int v = Integer.parseInt(parts[1]); return (v >= 0 && v <= 2) ? v : 0; }
        catch (NumberFormatException ignored) { return 0; }
    }

    private static String modeLabel(Context ctx, int mode) {
        switch (mode) {
            case 1: return ObsLanguage.t(ctx, "Estándar", "Padrão", "Standard");
            case 2: return ObsLanguage.t(ctx, "Sin procesar", "Sem processamento", "Raw");
            case 3: return ObsLanguage.t(ctx, "Voz/AEC", "Voz/AEC", "Voice/AEC");
            case 4: return ObsLanguage.t(ctx, "Ambiente", "Ambiente", "Ambient");
            default: return "Auto";
        }
    }

    private String detectBlockedPlaybackSource(int activeUsageMask) {
        Context ctx = context != null ? context : ObsHost.getAppContext();
        if (ctx == null) return "";
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return "";
            String bestLabel = "";
            boolean explicitBlock = false;
            List<AudioPlaybackConfiguration> configs = am.getActivePlaybackConfigurations();
            if (configs != null) {
                for (AudioPlaybackConfiguration cfg : configs) {
                    if (cfg == null) continue;
                    AudioAttributes attrs = cfg.getAudioAttributes();
                    if (attrs == null) continue;
                    int usage = attrs.getUsage();
                    String label;
                    switch (usage) {
                        case AudioAttributes.USAGE_GAME:
                            if ((activeUsageMask & 2) == 0) continue;
                            label = ObsLanguage.t(ctx, "el juego abierto", "o jogo aberto", "the active game");
                            break;
                        case AudioAttributes.USAGE_MEDIA:
                            if ((activeUsageMask & 1) == 0) continue;
                            label = ObsLanguage.t(ctx, "la app multimedia activa", "o app multimídia ativo", "the active media app");
                            break;
                        case AudioAttributes.USAGE_VOICE_COMMUNICATION:
                        case AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING:
                            label = ObsLanguage.t(ctx, "la llamada o chat de voz", "a chamada ou chat de voz", "the voice call or chat");
                            break;
                        case AudioAttributes.USAGE_ASSISTANT:
                            label = ObsLanguage.t(ctx, "el asistente de voz", "o assistente de voz", "the voice assistant");
                            break;
                        case AudioAttributes.USAGE_UNKNOWN:
                            if ((activeUsageMask & 4) == 0) continue;
                            label = ObsLanguage.t(ctx, "la app que reproduce audio", "o app que reproduz áudio", "the audio playback app");
                            break;
                        default:
                            continue;
                    }
                    if (Build.VERSION.SDK_INT >= 29) {
                        int policy = attrs.getAllowedCapturePolicy();
                        if (policy == AudioAttributes.ALLOW_CAPTURE_BY_NONE
                                || policy == AudioAttributes.ALLOW_CAPTURE_BY_SYSTEM) {
                            explicitBlock = true;
                            bestLabel = label;
                            break;
                        }
                    }
                    if (bestLabel.isEmpty()) bestLabel = label;
                }
            }
            if (explicitBlock || !bestLabel.isEmpty()) return bestLabel;
            if ((activeUsageMask & 1) != 0 && am.isMusicActive()) {
                return ObsLanguage.t(ctx, "la app que reproduce audio", "o app que reproduz áudio", "the audio playback app");
            }
        } catch (Throwable ignored) {}
        return "";
    }

    AudioCaptureController(MediaProjection projection, Runnable failure) {
        this(null, projection, "default", failure);
    }

    AudioCaptureController(Context context, MediaProjection projection, int preferredDeviceId, Runnable failure) {
        this(context, projection, preferredDeviceId > 0 ? String.valueOf(preferredDeviceId) : "default", failure);
    }

    AudioCaptureController(Context context, MediaProjection projection, String preferredDeviceSpec, Runnable failure) {
        this.context = context;
        this.projection = projection;
        this.preferredDeviceSpec = (preferredDeviceSpec == null || preferredDeviceSpec.isEmpty()) ? "default" : preferredDeviceSpec;
        this.baseDeviceSpec = stripSpecSuffix(this.preferredDeviceSpec);
        this.requestedMode = parseModeFromSpec(this.preferredDeviceSpec);
        this.requestedChannels = parseChannelsFromSpec(this.preferredDeviceSpec);
        this.kind = projection == null ? 1 : 3;
        this.playbackUsageMask = this.kind == 3 ? parsePlaybackUsageMask(this.preferredDeviceSpec) : 7;
        this.playbackMono = this.kind == 3 && parsePlaybackMono(this.preferredDeviceSpec);
        this.playbackExcludeSelf = this.kind != 3 || parsePlaybackExcludeSelf(this.preferredDeviceSpec);
        this.failure = failure;
    }

    static boolean isExternalOrHeadsetAudio(int type) {
        if (isUsbOrExternalAudio(type)
            || type == AudioDeviceInfo.TYPE_WIRED_HEADSET
            || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
            return true;
        }
        if (Build.VERSION.SDK_INT >= 31 && type == AudioDeviceInfo.TYPE_BLE_HEADSET) return true;
        return false;
    }

    static boolean isUsbOrExternalAudio(int type) {
        if (type == AudioDeviceInfo.TYPE_USB_DEVICE
            || type == AudioDeviceInfo.TYPE_USB_HEADSET
            || type == AudioDeviceInfo.TYPE_USB_ACCESSORY
            || type == AudioDeviceInfo.TYPE_LINE_ANALOG
            || type == AudioDeviceInfo.TYPE_LINE_DIGITAL
            || type == AudioDeviceInfo.TYPE_HDMI
            || type == AudioDeviceInfo.TYPE_HDMI_ARC
            || type == AudioDeviceInfo.TYPE_AUX_LINE) {
            return true;
        }
        if (Build.VERSION.SDK_INT >= 31 && type == AudioDeviceInfo.TYPE_HDMI_EARC) return true;
        return false;
    }

    private static boolean isIgnoredInputType(int type) {
        return type == AudioDeviceInfo.TYPE_TELEPHONY
            || type == AudioDeviceInfo.TYPE_FM_TUNER
            || type == AudioDeviceInfo.TYPE_TV_TUNER
            || type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            || type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX
            || type == AudioDeviceInfo.TYPE_IP;
    }

    private static String normalizeName(CharSequence cs) {
        if (cs == null) return "";
        return cs.toString().replace('\t', ' ').replace('\n', ' ').replace('|', ' ').trim();
    }

    private static boolean isCaptureCardVendorOrName(int vid, String nameLower) {
        // Known USB HDMI/SDI capture card vendors (Elgato, MacroSilicon MS2109/2130, AverMedia, Blackmagic, Magewell, Yuan, Genki)
        if (vid == 0x0FD9 || vid == 0x534D || vid == 0x07CA || vid == 0x1EDB
                || vid == 0x2935 || vid == 0x1164 || vid == 0x32ED) {
            return true;
        }
        if (nameLower == null || nameLower.isEmpty()) return false;
        return nameLower.contains("capture") || nameLower.contains("hdmi") || nameLower.contains("elgato")
            || nameLower.contains("cam link") || nameLower.contains("hd60") || nameLower.contains("4k60")
            || nameLower.contains("avermedia") || nameLower.contains("macrosilicon") || nameLower.contains("ms2109")
            || nameLower.contains("ms2130") || nameLower.contains("hagibis") || nameLower.contains("shadowcast")
            || nameLower.contains("blackmagic") || nameLower.contains("atem") || nameLower.contains("magewell")
            || nameLower.contains("epiphan") || nameLower.contains("usb3. 0") || nameLower.contains("usb video")
            || nameLower.contains("fhd capture") || nameLower.contains("roland");
    }

    private static Set<String> findUsbVideoAudioNames(Context context, boolean captureCardsOnly) {
        Set<String> names = new LinkedHashSet<>();
        if (context == null) return names;
        try {
            UsbManager um = context.getSystemService(UsbManager.class);
            if (um == null) return names;
            for (UsbDevice ud : um.getDeviceList().values()) {
                boolean hasVideo = false;
                boolean hasAudio = false;
                for (int i = 0; i < ud.getInterfaceCount(); ++i) {
                    int cls = ud.getInterface(i).getInterfaceClass();
                    if (cls == UsbConstants.USB_CLASS_VIDEO) hasVideo = true;
                    if (cls == UsbConstants.USB_CLASS_AUDIO) hasAudio = true;
                }
                if (hasVideo && hasAudio) {
                    String prod = normalizeName(ud.getProductName()).toLowerCase(java.util.Locale.ROOT);
                    boolean isCapCard = isCaptureCardVendorOrName(ud.getVendorId(), prod);
                    if (isCapCard == captureCardsOnly && !prod.isEmpty()) {
                        names.add(prod);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return names;
    }

    static boolean isUsbCaptureCardAudio(Context context, AudioDeviceInfo dev) {
        if (dev == null) return false;
        int type = dev.getType();
        if (type != AudioDeviceInfo.TYPE_USB_DEVICE && type != AudioDeviceInfo.TYPE_USB_HEADSET) {
            return false;
        }
        String nameLower = normalizeName(dev.getProductName()).toLowerCase(java.util.Locale.ROOT);
        if (isCaptureCardVendorOrName(0, nameLower)) return true;
        for (String cap : findUsbVideoAudioNames(context, true)) {
            if (!nameLower.isEmpty() && (nameLower.contains(cap) || cap.contains(nameLower))) {
                return true;
            }
        }
        return false;
    }

    static boolean isWebcamAudioDevice(Context context, AudioDeviceInfo dev) {
        if (dev == null) return false;
        int type = dev.getType();
        if (type != AudioDeviceInfo.TYPE_USB_DEVICE && type != AudioDeviceInfo.TYPE_USB_HEADSET) {
            return false;
        }
        // Never classify an HDMI capture card as a webcam microphone!
        if (isUsbCaptureCardAudio(context, dev)) return false;
        String nameLower = normalizeName(dev.getProductName()).toLowerCase(java.util.Locale.ROOT);
        Set<String> uvcWebcamNames = findUsbVideoAudioNames(context, false);
        for (String uvc : uvcWebcamNames) {
            if (!nameLower.isEmpty() && (nameLower.contains(uvc) || uvc.contains(nameLower))) {
                return true;
            }
        }
        if (nameLower.contains("webcam") || nameLower.contains("uvc") || nameLower.contains("camera")
            || nameLower.contains("camara") || nameLower.contains("c920") || nameLower.contains("c922")
            || nameLower.contains("c270") || nameLower.contains("brio")) {
            return true;
        }
        return false;
    }

    private static String describeInputType(int type, boolean isWebcam, boolean isCaptureCard) {
        if (isCaptureCard) return "Audio Capturadora HDMI USB";
        if (isWebcam) return "Micrófono Webcam USB";
        if (type == AudioDeviceInfo.TYPE_USB_DEVICE || type == AudioDeviceInfo.TYPE_USB_ACCESSORY) return "Interfaz Audio USB";
        if (type == AudioDeviceInfo.TYPE_USB_HEADSET) return "Audio USB";
        if (type == AudioDeviceInfo.TYPE_LINE_ANALOG || type == AudioDeviceInfo.TYPE_LINE_DIGITAL || type == AudioDeviceInfo.TYPE_AUX_LINE) return "Entrada de Línea";
        if (type == AudioDeviceInfo.TYPE_HDMI || type == AudioDeviceInfo.TYPE_HDMI_ARC) return "Audio HDMI";
        if (type == AudioDeviceInfo.TYPE_WIRED_HEADSET) return "Micrófono con cable";
        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLE_HEADSET) return "Micrófono Bluetooth";
        if (type == AudioDeviceInfo.TYPE_BUILTIN_MIC) return "Micrófono integrado";
        return "Entrada externa";
    }

    private static String makeDeviceToken(AudioDeviceInfo dev) {
        String name = normalizeName(dev.getProductName());
        String addr = normalizeName(dev.getAddress());
        if (!name.isEmpty()) {
            if (!addr.isEmpty() && dev.getType() == AudioDeviceInfo.TYPE_BUILTIN_MIC) {
                return "dev:" + dev.getType() + "|" + name + "|" + addr;
            }
            return "dev:" + dev.getType() + "|" + name;
        }
        return "id:" + dev.getId();
    }

    static boolean matchesDeviceSpec(String spec, AudioDeviceInfo dev) {
        String base = stripSpecSuffix(spec);
        if (base.isEmpty() || "default".equals(base) || dev == null) return false;
        if ("builtin".equals(base)) return dev.getType() == AudioDeviceInfo.TYPE_BUILTIN_MIC;
        if (base.startsWith("dev:")) {
            String[] parts = base.substring(4).split("\\|", 3);
            if (parts.length >= 2 && !parts[1].isEmpty()) {
                try {
                    int wantType = Integer.parseInt(parts[0]);
                    if (dev.getType() == wantType && parts[1].equalsIgnoreCase(normalizeName(dev.getProductName()))) {
                        if (parts.length == 3 && !parts[2].isEmpty()) {
                            return parts[2].equalsIgnoreCase(normalizeName(dev.getAddress()));
                        }
                        return true;
                    }
                } catch (NumberFormatException ignored) {}
            }
            return false;
        }
        if (base.startsWith("id:")) {
            try { return Integer.parseInt(base.substring(3)) == dev.getId(); } catch (NumberFormatException ignored) { return false; }
        }
        try {
            return Integer.parseInt(base) == dev.getId();
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    static String listAudioInputs(Context context) {
        StringBuilder ext = new StringBuilder();
        StringBuilder other = new StringBuilder();
        StringBuilder webcams = new StringBuilder();
        try {
            AudioManager am = context.getSystemService(AudioManager.class);
            if (am == null) return "";
            AudioDeviceInfo[] devs = am.getDevices(AudioManager.GET_DEVICES_INPUTS);
            Log.i("ObsAudio", "Enumerating " + devs.length + " Android audio input devices");
            int builtinCount = 0;
            Set<String> seenTokens = new LinkedHashSet<>();
            for (AudioDeviceInfo dev : devs) {
                int type = dev.getType();
                if (isIgnoredInputType(type)) continue;
                boolean captureCard = isUsbCaptureCardAudio(context, dev);
                boolean webcam = !captureCard && isWebcamAudioDevice(context, dev);
                String name = normalizeName(dev.getProductName());
                if (name.isEmpty()) name = "Dispositivo " + dev.getId();
                String prefix = describeInputType(type, webcam, captureCard);
                String addr = "";
                if (type == AudioDeviceInfo.TYPE_BUILTIN_MIC) {
                    builtinCount++;
                    String rawAddr = dev.getAddress();
                    if (rawAddr != null && !rawAddr.isEmpty()) addr = " [" + rawAddr + "]";
                    else if (builtinCount > 1) addr = " #" + builtinCount;
                }
                String token = makeDeviceToken(dev);
                if (!seenTokens.add(token)) {
                    token = "id:" + dev.getId();
                    seenTokens.add(token);
                }
                String line = token + "\t" + prefix + ": " + name + addr + " (ID " + dev.getId() + ")\n";
                Log.i("ObsAudio", "  input id=" + dev.getId() + " type=" + type + " webcam=" + webcam + " name=" + name);
                if (webcam) webcams.append(line);
                else if (isUsbOrExternalAudio(type)) ext.append(line);
                else other.append(line);
            }
            // Log any USB Audio Class devices visible to UsbManager for diagnostics
            try {
                UsbManager um = context.getSystemService(UsbManager.class);
                if (um != null) {
                    for (UsbDevice ud : um.getDeviceList().values()) {
                        for (int i = 0; i < ud.getInterfaceCount(); ++i) {
                            UsbInterface intf = ud.getInterface(i);
                            if (intf.getInterfaceClass() == UsbConstants.USB_CLASS_AUDIO) {
                                Log.i("ObsAudio", "  UsbManager audio class dev=" + ud.getProductName()
                                    + " vid=" + ud.getVendorId() + " pid=" + ud.getProductId());
                                break;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}
        } catch (Exception e) {
            Log.w("ObsAudio", "listAudioInputs failed", e);
        }
        return ext.toString() + other.toString() + webcams.toString();
    }

    private AudioDeviceInfo findPreferredDevice() {
        if (context == null) return null;
        AudioManager am = context.getSystemService(AudioManager.class);
        if (am == null) return null;
        AudioDeviceInfo[] devs = am.getDevices(AudioManager.GET_DEVICES_INPUTS);
        AudioDeviceInfo firstDedicatedUsb = null;
        AudioDeviceInfo firstBuiltin = null;
        for (AudioDeviceInfo dev : devs) {
            int type = dev.getType();
            if (isIgnoredInputType(type)) continue;
            if (matchesDeviceSpec(baseDeviceSpec, dev)) {
                return dev;
            }
            if (firstBuiltin == null && type == AudioDeviceInfo.TYPE_BUILTIN_MIC) {
                firstBuiltin = dev;
            }
            if (firstDedicatedUsb == null && isUsbOrExternalAudio(type) && !isWebcamAudioDevice(context, dev)) {
                firstDedicatedUsb = dev;
            }
        }
        if ("builtin".equals(baseDeviceSpec)) return firstBuiltin;
        // On default (or if a previously selected USB device is unplugged): prefer a dedicated USB audio interface;
        // if only a USB webcam is connected, explicitly stay on the phone's built-in microphone instead of hijacking!
        return firstDedicatedUsb != null ? firstDedicatedUsb : firstBuiltin;
    }

    private AudioRecord buildMicRecorder(AudioDeviceInfo preferred, int sampleRate, int channels, int audioSource, boolean useIndexMask) {
        int channelMask = channels == 1 ? AudioFormat.CHANNEL_IN_MONO : AudioFormat.CHANNEL_IN_STEREO;
        int minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) minBuf = sampleRate * channels * 2 / 10;
        int buffer = Math.max(minBuf * 2, 16384);
        try {
            AudioFormat.Builder fmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate);
            if (useIndexMask) {
                fmt.setChannelIndexMask(channels == 1 ? 0x1 : 0x3);
            } else {
                fmt.setChannelMask(channelMask);
            }
            AudioRecord rec = new AudioRecord.Builder()
                .setAudioSource(audioSource)
                .setAudioFormat(fmt.build())
                .setBufferSizeInBytes(buffer)
                .build();
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                rec.release();
                return null;
            }
            if (preferred != null) {
                boolean ok = rec.setPreferredDevice(preferred);
                Log.i("ObsAudio", "setPreferredDevice(" + preferred.getProductName() + " id=" + preferred.getId()
                    + " type=" + preferred.getType() + " idxMask=" + useIndexMask + " sr=" + sampleRate
                    + " ch=" + channels + " src=" + audioSource + ") -> " + ok);
            }
            return rec;
        } catch (Throwable t) {
            Log.w("ObsAudio", "buildMicRecorder failed sr=" + sampleRate + " ch=" + channels
                + " src=" + audioSource + " idxMask=" + useIndexMask + ": " + t.getMessage());
            return null;
        }
    }

    private List<Integer> candidateSampleRates(AudioDeviceInfo dev) {
        Set<Integer> rates = new LinkedHashSet<>();
        final boolean isBt = BluetoothMicRoute.isBluetooth(dev);
        final int[] prefs = isBt
            ? new int[]{16000, 48000, 44100, 8000}
            : new int[]{48000, 44100, 32000, 16000};
        if (dev != null) {
            int[] supported = dev.getSampleRates();
            if (supported != null && supported.length > 0) {
                for (int pref : prefs) {
                    for (int r : supported) {
                        if (r == pref) rates.add(r);
                    }
                }
                for (int r : supported) {
                    if (r >= 8000 && r <= 96000 && rates.size() < 4) rates.add(r);
                }
            }
        }
        if (isBt) {
            rates.add(16000);
            rates.add(48000);
        } else {
            rates.add(48000);
            rates.add(44100);
        }
        List<Integer> list = new ArrayList<>(rates);
        return list.size() > 2 ? list.subList(0, 2) : list;
    }

    private int[] candidateChannels(AudioDeviceInfo dev, boolean ext, boolean webcam) {
        if (requestedChannels == 1) return new int[]{1, 2};
        if (requestedChannels == 2) return new int[]{2, 1};
        if (dev != null) {
            int[] chs = dev.getChannelCounts();
            if (chs != null && chs.length > 0) {
                boolean has1 = false, has2 = false;
                for (int c : chs) {
                    if (c == 1) has1 = true;
                    if (c >= 2) has2 = true;
                }
                if (has1 && !has2) return new int[]{1};
                if (has2 && !has1) return new int[]{2};
            }
        }
        return (ext && !webcam) ? new int[]{2, 1} : new int[]{1, 2};
    }

    private int[] candidateAudioSources(boolean btActive, boolean ext) {
        if (btActive) return new int[]{MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.MIC};
        switch (requestedMode) {
            case 1: return new int[]{MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.DEFAULT};
            case 2: return new int[]{MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.DEFAULT};
            case 3: return new int[]{MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.MIC};
            case 4: return new int[]{MediaRecorder.AudioSource.CAMCORDER, MediaRecorder.AudioSource.MIC};
            default:
                return ext
                    ? new int[]{MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.DEFAULT}
                    : new int[]{MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.DEFAULT};
        }
    }

    static boolean needsBluetoothPermission(Context context, String specList) {
        if (Build.VERSION.SDK_INT < 31 || context == null || specList == null || specList.isEmpty()) return false;
        for (String line : specList.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            if (BluetoothMicRoute.isBluetooth(new AudioCaptureController(context, null, trimmed, () -> {}).findPreferredDevice())) {
                return true;
            }
        }
        return false;
    }

    private void publishMicStatus(AudioDeviceInfo routed, int sampleRate, int outChannels) {
        if (kind != 1) return;
        Context ctx = context != null ? context : ObsHost.getAppContext();
        String devName = routed != null ? normalizeName(routed.getProductName()) : "";
        if (devName.isEmpty()) devName = ObsLanguage.t(ctx, "Micrófono", "Microfone", "Microphone");
        String chLabel = outChannels == 1 ? "Mono" : ObsLanguage.t(ctx, "Estéreo", "Estéreo", "Stereo");
        ACTIVE_MIC_STATUS.put(preferredDeviceSpec,
            ObsLanguage.t(ctx, "Activo", "Ativo", "Active")
                + " · " + devName + " · " + sampleRate + " Hz · " + chLabel + " · " + modeLabel(ctx, requestedMode));
    }

    private List<Integer> candidatePlaybackSampleRates() {
        Set<Integer> rates = new LinkedHashSet<>();
        try {
            AudioManager am = context != null ? context.getSystemService(AudioManager.class) : null;
            if (am != null) {
                String nativeSr = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE);
                if (nativeSr != null && !nativeSr.isEmpty()) {
                    int parsed = Integer.parseInt(nativeSr.trim());
                    if (parsed == 48000 || parsed == 44100) rates.add(parsed);
                }
            }
        } catch (Throwable ignored) {}
        rates.add(48000);
        rates.add(44100);
        return new ArrayList<>(rates);
    }

    @SuppressWarnings("MissingPermission")
    private AudioRecord buildPlaybackRecorder(int sampleRate) {
        int channelMask = AudioFormat.CHANNEL_IN_STEREO;
        int minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) minBuf = sampleRate * 4 / 10;
        int buffer = Math.max(minBuf * 2, 16384);
        try {
            AudioPlaybackCaptureConfiguration.Builder cfg = new AudioPlaybackCaptureConfiguration.Builder(projection);
            int mask = playbackUsageMask != 0 ? playbackUsageMask : 7;
            if ((mask & 1) != 0) cfg.addMatchingUsage(AudioAttributes.USAGE_MEDIA);
            if ((mask & 2) != 0) cfg.addMatchingUsage(AudioAttributes.USAGE_GAME);
            if ((mask & 4) != 0) cfg.addMatchingUsage(AudioAttributes.USAGE_UNKNOWN);
            if (playbackExcludeSelf) {
                cfg.excludeUid(android.os.Process.myUid());
            }
            AudioRecord rec = new AudioRecord.Builder()
                .setAudioFormat(new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .build())
                .setBufferSizeInBytes(buffer)
                .setAudioPlaybackCaptureConfig(cfg.build())
                .build();
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                rec.release();
                return null;
            }
            return rec;
        } catch (Throwable t) {
            Log.w("ObsAudio", "buildPlaybackRecorder failed sr=" + sampleRate + " mask=" + playbackUsageMask + ": " + t.getMessage());
            return null;
        }
    }

    @SuppressWarnings("MissingPermission") void start() {
        running = true;
        AUDIO_START_EXECUTOR.execute(() -> {
            synchronized (lifecycle) {
                if (!running) return;
                try {
                    if (!NativeBridge.enableCapture(kind, true)) throw new IllegalStateException("OBS audio source unavailable");
                    int channels = kind == 1 ? 1 : 2;
                    int sampleRate = 48000;
                    if (projection == null) {
                        AudioDeviceInfo preferred = findPreferredDevice();
                        AudioManager am = context != null ? context.getSystemService(AudioManager.class) : null;
                        bluetoothRoute = BluetoothMicRoute.acquire(am, preferred);
                        boolean ext = preferred != null && isUsbOrExternalAudio(preferred.getType());
                        boolean webcam = preferred != null && isWebcamAudioDevice(context, preferred);
                        List<Integer> rates = candidateSampleRates(preferred);
                        int[] chOrder = candidateChannels(preferred, ext, webcam);
                        int[] srcOrder = candidateAudioSources(bluetoothRoute != null, ext);
                        // For USB/external audio devices (interfaces AND webcams), try channelIndexMask first!
                        // On Android AIDL/Qualcomm/Samsung HALs, "primary input" has maxActiveCount=1 and shares
                        // Built-In Mic + USB, whereas "hifi_input" is a dedicated USB-only MixPort that supports
                        // AUDIO_CHANNEL_INDEX_MASK_2 (0x80000003) and runs CONCURRENTLY with Built-In Mic!
                        boolean[] idxOrder = ext ? new boolean[]{true, false} : new boolean[]{false};

                        AudioRecord fallbackRec = null;
                        int fallbackCh = channels;
                        int fallbackSr = sampleRate;
                        boolean matchedExact = false;
                        int probeAttempts = 0;
                        final int maxProbeAttempts = 12;

                        outer:
                        for (int src : srcOrder) {
                            for (boolean useIdx : idxOrder) {
                                for (int ch : chOrder) {
                                    for (int sr : rates) {
                                        if (!running) break outer;
                                        if (++probeAttempts > maxProbeAttempts) break outer;
                                        AudioRecord cand = buildMicRecorder(preferred, sr, ch, src, useIdx);
                                        if (cand == null) continue;
                                        try {
                                            cand.startRecording();
                                        } catch (Throwable t) {
                                            cand.release();
                                            continue;
                                        }
                                        AudioDeviceInfo routed = cand.getRoutedDevice();
                                        boolean exactRoute = (preferred == null)
                                            || (routed != null && routed.getId() == preferred.getId());
                                        if (exactRoute) {
                                            if (fallbackRec != null) {
                                                try { fallbackRec.stop(); } catch (Throwable ignored) {}
                                                fallbackRec.release();
                                                fallbackRec = null;
                                            }
                                            recorder = cand;
                                            int actualCh = cand.getChannelCount();
                                            channels = actualCh > 0 ? actualCh : ch;
                                            sampleRate = cand.getSampleRate();
                                            matchedExact = true;
                                            break outer;
                                        }
                                        Log.w("ObsAudio", "Route mismatch for spec=" + preferredDeviceSpec
                                            + " (wanted id=" + preferred.getId() + " " + preferred.getProductName()
                                            + ", got id=" + (routed != null ? routed.getId() : -1)
                                            + " " + (routed != null ? routed.getProductName() : "null")
                                            + ") idxMask=" + useIdx + " src=" + src + " ch=" + ch + " sr=" + sr);
                                        if (fallbackRec == null) {
                                            fallbackRec = cand;
                                            int actualCh = cand.getChannelCount();
                                            fallbackCh = actualCh > 0 ? actualCh : ch;
                                            fallbackSr = cand.getSampleRate();
                                        } else {
                                            try { cand.stop(); } catch (Throwable ignored) {}
                                            cand.release();
                                        }
                                    }
                                }
                            }
                        }
                        if (!matchedExact && fallbackRec != null) {
                            recorder = fallbackRec;
                            channels = fallbackCh;
                            sampleRate = fallbackSr;
                        }
                        if (recorder != null) {
                            final int statusSr = sampleRate > 0 ? sampleRate : 48000;
                            final int statusOutCh = (requestedChannels == 1) ? 1 : channels;
                            try {
                                recorder.addOnRoutingChangedListener(routing -> {
                                    AudioDeviceInfo r = routing != null ? routing.getRoutedDevice() : null;
                                    Log.i("ObsAudio", "Routing changed for spec=" + preferredDeviceSpec
                                        + " -> " + (r != null ? (r.getProductName() + " id=" + r.getId() + " type=" + r.getType()) : "null"));
                                    if (running && r != null) publishMicStatus(r, statusSr, statusOutCh);
                                }, null);
                            } catch (Throwable ignored) {}
                        }
                    } else {
                        if (Build.VERSION.SDK_INT < 29) {
                            throw new IllegalStateException("AudioPlaybackCapture requires Android 10+");
                        }
                        Context permCtx = context != null ? context : ObsHost.getAppContext();
                        if (permCtx != null && permCtx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                            sPlaybackMissingRecordAudio = true;
                            throw new SecurityException("RECORD_AUDIO permission required for AudioPlaybackCapture");
                        }
                        sPlaybackMissingRecordAudio = false;
                        for (int sr : candidatePlaybackSampleRates()) {
                            if (!running) break;
                            AudioRecord cand = buildPlaybackRecorder(sr);
                            if (cand == null) continue;
                            try {
                                cand.startRecording();
                                recorder = cand;
                                int actualCh = cand.getChannelCount();
                                channels = actualCh > 0 ? actualCh : 2;
                                sampleRate = cand.getSampleRate() > 0 ? cand.getSampleRate() : sr;
                                break;
                            } catch (Throwable t) {
                                Log.w("ObsAudio", "Playback startRecording failed sr=" + sr + ": " + t.getMessage());
                                try { cand.stop(); } catch (Throwable ignored) {}
                                cand.release();
                            }
                        }
                    }
                    if (recorder == null || recorder.getState() != AudioRecord.STATE_INITIALIZED) {
                        throw new IllegalStateException("AudioRecord not initialized");
                    }
                    AudioRecord active = recorder;
                    int finalChannels = channels;
                    int finalSr = sampleRate > 0 ? sampleRate : 48000;
                    AudioDeviceInfo routed = recorder.getRoutedDevice();
                    if (kind == 1) {
                        publishMicStatus(routed, finalSr, (requestedChannels == 1) ? 1 : finalChannels);
                    } else {
                        sPlaybackSampleRate = finalSr;
                        sPlaybackOutChannels = (playbackMono && finalChannels == 2) ? 1 : finalChannels;
                        sPlaybackUsageMask = playbackUsageMask;
                    }
                    thread = new Thread(() -> capture(active, finalChannels, finalSr),
                        kind == 1 ? ("OBS-Mic-" + preferredDeviceSpec) : "OBS-PlaybackAudio");
                    thread.start();
                    Log.i("ObsAudio", "AudioRecord started kind=" + kind + " preferredSpec=" + preferredDeviceSpec
                        + " routed=" + (routed != null ? (routed.getProductName() + " id=" + routed.getId() + " type=" + routed.getType()) : "null")
                        + " sampleRate=" + finalSr + " channels=" + finalChannels
                        + (((kind == 1 && requestedChannels == 1) || (kind == 3 && playbackMono)) && finalChannels == 2 ? " (downmix->mono)" : ""));
                } catch (Exception error) {
                    if (kind == 1) ACTIVE_MIC_STATUS.remove(preferredDeviceSpec);
                    if (kind == 3) {
                        sPlaybackCaptureActive = false;
                        sPlaybackCaptureSilenced = false;
                        sPlaybackBlockedSource = "";
                    }
                    if (bluetoothRoute != null) { bluetoothRoute.close(); bluetoothRoute = null; }
                    Log.e("ObsAudio", "Audio capture start failed", error);
                    failure.run();
                }
            }
        });
    }

    private void capture(AudioRecord active, int channels, int sampleRate) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
        // Align capture reads to exact 20 ms HAL burst (960 frames @ 48 kHz, 882 @ 44.1 kHz, 320 @ 16 kHz BT SCO).
        int chunkFrames = Math.max(160, Math.min(2048, sampleRate / 50));
        ByteBuffer buffer = ByteBuffer.allocateDirect(chunkFrames * channels * 2).order(ByteOrder.nativeOrder());
        boolean downmixMono = ((kind == 1 && requestedChannels == 1) || (kind == 3 && playbackMono)) && channels == 2;
        ByteBuffer monoBuffer = downmixMono ? ByteBuffer.allocateDirect(chunkFrames * 2).order(ByteOrder.nativeOrder()) : null;
        AudioTimestamp timestamp = new AudioTimestamp();
        long framesRead = 0;
        long lastSentTsNs = 0;
        long silentPlaybackFrames = 0;
        long lastSilenceCheckMs = 0L;
        boolean loggedSilence = false;
        if (kind == 3) {
            sPlaybackCaptureActive = true;
            sPlaybackCaptureSilenced = false;
            sPlaybackBlockedSource = "";
            sPlaybackMissingRecordAudio = false;
            sPlaybackSampleRate = sampleRate;
            sPlaybackOutChannels = downmixMono ? 1 : channels;
            sPlaybackUsageMask = playbackUsageMask;
        }
        try {
            while (running) {
                buffer.clear();
                int bytes = active.read(buffer, buffer.capacity(), AudioRecord.READ_BLOCKING);
                if (bytes <= 0) { if (running) throw new IllegalStateException("AudioRecord read " + bytes); break; }
                int frames = bytes / (2 * channels);
                long wallStart = System.nanoTime() - frames * 1_000_000_000L / sampleRate;
                long start = wallStart;
                if (active.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
                        && timestamp.nanoTime > 0) {
                    long halStart = timestamp.nanoTime + (framesRead - timestamp.framePosition) * 1_000_000_000L / sampleRate;
                    // Guard against 32-bit HAL framePosition wrap or stale post-routing timestamps (>250 ms drift).
                    if (Math.abs(halStart - wallStart) <= 250_000_000L) {
                        start = halStart;
                    }
                }
                if (lastSentTsNs > 0 && start <= lastSentTsNs) {
                    start = lastSentTsNs + 1_000L;
                }
                lastSentTsNs = start;
                if (kind == 1) {
                    if (downmixMono && monoBuffer != null) {
                        monoBuffer.clear();
                        for (int i = 0; i < frames; ++i) {
                            int l = buffer.getShort(i * 4);
                            int r = buffer.getShort(i * 4 + 2);
                            monoBuffer.putShort(i * 2, (short) ((l + r) >> 1));
                        }
                        NativeBridge.audioFrameForDevice(preferredDeviceSpec, monoBuffer, frames * 2, 1, sampleRate, start);
                    } else {
                        NativeBridge.audioFrameForDevice(preferredDeviceSpec, buffer, bytes, channels, sampleRate, start);
                    }
                    CaptureService.inputSubmitted(false);
                } else {
                    // Low-overhead silence probe (32 sample points) to detect apps blocking AudioPlaybackCapture
                    boolean anySignal = false;
                    int sampleCount = bytes / 2;
                    int stride = Math.max(1, sampleCount / 32);
                    for (int i = 0; i < sampleCount; i += stride) {
                        if (buffer.getShort(i * 2) != 0) { anySignal = true; break; }
                    }
                    if (anySignal) {
                        silentPlaybackFrames = 0;
                        sPlaybackCaptureSilenced = false;
                        sPlaybackBlockedSource = "";
                        loggedSilence = false;
                    } else {
                        silentPlaybackFrames += frames;
                        if (silentPlaybackFrames >= (long) sampleRate * 3L) {
                            long nowMs = android.os.SystemClock.elapsedRealtime();
                            if (nowMs - lastSilenceCheckMs >= 1500L) {
                                lastSilenceCheckMs = nowMs;
                                String blockedSource = detectBlockedPlaybackSource(playbackUsageMask);
                                if (!blockedSource.isEmpty()) {
                                    sPlaybackBlockedSource = blockedSource;
                                    sPlaybackCaptureSilenced = true;
                                    if (!loggedSilence) {
                                        loggedSilence = true;
                                        Log.w("ObsAudio", "AudioPlaybackCapture sustained digital silence (>3s) while active playback detected (" + blockedSource + "): target app disallows playback capture.");
                                    }
                                } else {
                                    sPlaybackCaptureSilenced = false;
                                    sPlaybackBlockedSource = "";
                                }
                            }
                        }
                    }
                    if (downmixMono && monoBuffer != null) {
                        monoBuffer.clear();
                        for (int i = 0; i < frames; ++i) {
                            int l = buffer.getShort(i * 4);
                            int r = buffer.getShort(i * 4 + 2);
                            monoBuffer.putShort(i * 2, (short) ((l + r) >> 1));
                        }
                        NativeBridge.audioFrame(kind, monoBuffer, frames * 2, 1, sampleRate, start);
                    } else {
                        NativeBridge.audioFrame(kind, buffer, bytes, channels, sampleRate, start);
                    }
                }
                framesRead += frames;
            }
        } catch (Exception error) { if (running) { Log.e("ObsAudio", "Audio capture failed", error); failure.run(); } }
        finally {
            if (kind == 1) ACTIVE_MIC_STATUS.remove(preferredDeviceSpec);
            if (kind == 3) {
                sPlaybackCaptureActive = false;
                sPlaybackCaptureSilenced = false;
                sPlaybackBlockedSource = "";
                sPlaybackSampleRate = 0;
                sPlaybackOutChannels = 0;
            }
            synchronized (lifecycle) {
                // stop() may time out while a blocking AudioRecord read is unwinding.
                // Keep the recorder alive until this thread has left the native read call.
                if (!running && recorder == active) {
                    try { active.release(); } catch (IllegalStateException ignored) { }
                    recorder = null;
                    if (thread == Thread.currentThread()) thread = null;
                }
            }
        }
    }

    void stop() {
        stop(true);
    }

    void stop(boolean notifyDisable) {
        if (kind == 1) ACTIVE_MIC_STATUS.remove(preferredDeviceSpec);
        AudioRecord active;
        Thread worker;
        synchronized (lifecycle) {
            running = false;
            active = recorder;
            worker = thread;
        }
        if (active != null) {
            try { active.stop(); } catch (IllegalStateException ignored) { }
        }
        if (worker != null && worker != Thread.currentThread()) {
            try { worker.join(1500); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        }
        boolean workerStopped = worker == null || !worker.isAlive();
        synchronized (lifecycle) {
            if (active != null && recorder == active && workerStopped) {
                try { active.release(); } catch (IllegalStateException ignored) { }
                recorder = null;
                if (thread == worker) thread = null;
            }
        }
        if (!workerStopped) Log.e("ObsAudio", "Audio producer did not stop within 1500 ms (kind=" + kind + ")");
        synchronized (lifecycle) {
            if (bluetoothRoute != null) { bluetoothRoute.close(); bluetoothRoute = null; }
        }
        if (notifyDisable) {
            EngineRuntime.EXECUTOR.execute(() -> NativeBridge.enableCapture(kind, false));
        }
    }
}
