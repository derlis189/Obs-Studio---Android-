#include "android-session-gate.h"
#include "mobile-reconnect.h"
#ifdef OBS_RUST_CORE
#include "android-rust-core.h"
#endif
// SPDX-License-Identifier: GPL-2.0-or-later
#include <jni.h>
#include <obs.h>
#include <util/platform-android.h>
#include <android/log.h>
#include <signal.h>
#include <mutex>
#include <string>
#include <vector>

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *, void *)
{
    // Protect standalone Flutter processes (which never execute frontend/obs-main.cpp)
    // against process termination on broken sockets/pipes.
    signal(SIGPIPE, SIG_IGN);
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jint JNICALL
Java_org_obsandroid_port_NativeBridge_targetVideoFps(JNIEnv *, jclass)
{
    AndroidCallbackScope callback;
    if (!callback) return 0;
    obs_video_info ovi{};
    if (obs_initialized() && obs_get_video_info(&ovi) && ovi.fps_num > 0 && ovi.fps_den > 0) {
        int fps = int(ovi.fps_num / ovi.fps_den);
        if (fps >= 15 && fps <= 120) return fps;
    }
    return 30;
}

extern "C" JNIEXPORT jlong JNICALL
Java_org_obsandroid_port_NativeBridge_targetVideoIntervalNs(JNIEnv *, jclass)
{
    AndroidCallbackScope callback;
    if (!callback || !obs_initialized()) return 0;
    return static_cast<jlong>(obs_get_frame_interval_ns());
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_routeAvailable(JNIEnv*, jclass) {
    MobileReconnect::routeAvailable();
}

// ---------------------------------------------------------------------------
// Native Rust Core Bridges: SRTLA v2 Bonding, NEON WS Masking, Streaming B64
// ---------------------------------------------------------------------------

extern "C" JNIEXPORT jlong JNICALL
Java_org_obsandroid_port_NativeBridge_rustSrtlaCreate(JNIEnv *, jclass)
{
#ifdef OBS_RUST_CORE
    return reinterpret_cast<jlong>(obs_rust_srtla_create());
#else
    return 0;
#endif
}

extern "C" JNIEXPORT jint JNICALL
Java_org_obsandroid_port_NativeBridge_rustSrtlaPort(JNIEnv *, jclass, jlong handle)
{
#ifdef OBS_RUST_CORE
    return handle ? obs_rust_srtla_port(reinterpret_cast<const ObsRustSrtla *>(handle)) : 0;
#else
    (void)handle;
    return 0;
#endif
}

extern "C" JNIEXPORT jint JNICALL
Java_org_obsandroid_port_NativeBridge_rustSrtlaActivePaths(JNIEnv *, jclass, jlong handle)
{
#ifdef OBS_RUST_CORE
    return handle ? obs_rust_srtla_active_paths(reinterpret_cast<const ObsRustSrtla *>(handle)) : 0;
#else
    (void)handle;
    return 0;
#endif
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_rustSrtlaSetRoute(
    JNIEnv *env, jclass, jlong handle, jint index, jlong netHandle, jbyteArray ipBytes, jint port)
{
#ifdef OBS_RUST_CORE
    if (!handle) return JNI_FALSE;
    auto *s = reinterpret_cast<ObsRustSrtla *>(handle);
    if (!ipBytes) {
        return obs_rust_srtla_set_route(s, index, 0, nullptr, 0, 0) ? JNI_TRUE : JNI_FALSE;
    }
    const jsize len = env->GetArrayLength(ipBytes);
    if (len != 4 && len != 16) return JNI_FALSE;
    uint8_t ip[16]{};
    env->GetByteArrayRegion(ipBytes, 0, len, reinterpret_cast<jbyte *>(ip));
    if (port < 0 || port > 65535) return JNI_FALSE;
    return obs_rust_srtla_set_route(s, index, static_cast<int64_t>(netHandle), ip, size_t(len), uint16_t(port))
               ? JNI_TRUE
               : JNI_FALSE;
#else
    (void)env; (void)handle; (void)index; (void)netHandle; (void)ipBytes; (void)port;
    return JNI_FALSE;
#endif
}

extern "C" JNIEXPORT void JNICALL
Java_org_obsandroid_port_NativeBridge_rustSrtlaDestroy(JNIEnv *, jclass, jlong handle)
{
#ifdef OBS_RUST_CORE
    if (handle) obs_rust_srtla_destroy(reinterpret_cast<ObsRustSrtla *>(handle));
#else
    (void)handle;
#endif
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_rustWsMaskInplace(
    JNIEnv *env, jclass, jbyteArray payload, jint len, jint maskLe)
{
#ifdef OBS_RUST_CORE
    if (!payload || len <= 0) return JNI_TRUE;
    const jsize cap = env->GetArrayLength(payload);
    const size_t n = size_t(len < cap ? len : cap);
    jbyte *ptr = env->GetByteArrayElements(payload, nullptr);
    if (!ptr) return JNI_FALSE;
    obs_rust_ws_mask_inplace(reinterpret_cast<uint8_t *>(ptr), n, static_cast<uint32_t>(maskLe));
    env->ReleaseByteArrayElements(payload, ptr, 0);
    return JNI_TRUE;
#else
    (void)env; (void)payload; (void)len; (void)maskLe;
    return JNI_FALSE;
#endif
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_obsandroid_port_NativeBridge_rustExtractJsonImageB64(JNIEnv *env, jclass, jbyteArray jsonBytes)
{
#ifdef OBS_RUST_CORE
    if (!jsonBytes) return nullptr;
    const jsize len = env->GetArrayLength(jsonBytes);
    if (len < 16 || len > 16 * 1024 * 1024) return nullptr;
    jbyte *src = env->GetByteArrayElements(jsonBytes, nullptr);
    if (!src) return nullptr;
    // Decoded binary is always <= (len * 3) / 4 + 4
    const size_t maxOut = (size_t(len) * 3u) / 4u + 16u;
    std::vector<uint8_t> decoded(maxOut);
    const intptr_t outLen = obs_rust_extract_json_image_b64(
        reinterpret_cast<const uint8_t *>(src), size_t(len), decoded.data(), decoded.size());
    env->ReleaseByteArrayElements(jsonBytes, src, JNI_ABORT);
    if (outLen <= 0) return nullptr;
    jbyteArray out = env->NewByteArray(jsize(outLen));
    if (out) {
        env->SetByteArrayRegion(out, 0, jsize(outLen), reinterpret_cast<const jbyte *>(decoded.data()));
    }
    return out;
#else
    (void)env; (void)jsonBytes;
    return nullptr;
#endif
}

extern "C" JNIEXPORT jint JNICALL
Java_org_obsandroid_port_NativeBridge_rustParseVmcOsc(
    JNIEnv *env, jclass, jbyteArray data, jint len, jintArray metaOut, jfloatArray floatsOut)
{
#ifdef OBS_RUST_CORE
    if (!data || !metaOut || !floatsOut || len < 8) return 0;
    const jsize dcap = env->GetArrayLength(data);
    const size_t n = size_t(len < dcap ? len : dcap);
    const jsize mcap = env->GetArrayLength(metaOut) / 4;
    const jsize fcap = env->GetArrayLength(floatsOut) / 7;
    const size_t maxEvents = size_t(mcap < fcap ? mcap : fcap);
    if (maxEvents == 0) return 0;

    jbyte *src = env->GetByteArrayElements(data, nullptr);
    if (!src) return 0;
    const size_t capped = maxEvents < 64 ? maxEvents : 64;
    ObsRustVmcEvent evs[64]{};
    const size_t got = obs_rust_parse_vmc_osc(reinterpret_cast<const uint8_t *>(src), n, evs, capped);
    env->ReleaseByteArrayElements(data, src, JNI_ABORT);
    if (got == 0) return 0;

    jint meta[64 * 4];
    jfloat flts[64 * 7];
    for (size_t i = 0; i < got; ++i) {
        meta[i * 4 + 0] = jint(evs[i].kind);
        meta[i * 4 + 1] = jint(evs[i].blend_slot);
        meta[i * 4 + 2] = jint(evs[i].name_off);
        meta[i * 4 + 3] = jint(evs[i].name_len);
        flts[i * 7 + 0] = evs[i].v0;
        flts[i * 7 + 1] = evs[i].v1;
        flts[i * 7 + 2] = evs[i].v2;
        flts[i * 7 + 3] = evs[i].v3;
        flts[i * 7 + 4] = evs[i].v4;
        flts[i * 7 + 5] = evs[i].v5;
        flts[i * 7 + 6] = evs[i].v6;
    }
    env->SetIntArrayRegion(metaOut, 0, jsize(got * 4), meta);
    env->SetFloatArrayRegion(floatsOut, 0, jsize(got * 7), flts);
    return jint(got);
#else
    (void)env; (void)data; (void)len; (void)metaOut; (void)floatsOut;
    return -1;
#endif
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_rustConstTimeEq(JNIEnv *env, jclass, jbyteArray a, jbyteArray b)
{
#ifdef OBS_RUST_CORE
    if (!a || !b) return JNI_FALSE;
    const jsize la = env->GetArrayLength(a);
    const jsize lb = env->GetArrayLength(b);
    if (la != lb) return JNI_FALSE;
    jbyte *pa = env->GetByteArrayElements(a, nullptr);
    jbyte *pb = env->GetByteArrayElements(b, nullptr);
    bool eq = false;
    if (pa && pb) {
        eq = obs_rust_const_time_eq(
            reinterpret_cast<const uint8_t *>(pa), size_t(la),
            reinterpret_cast<const uint8_t *>(pb), size_t(lb));
    }
    if (pa) env->ReleaseByteArrayElements(a, pa, JNI_ABORT);
    if (pb) env->ReleaseByteArrayElements(b, pb, JNI_ABORT);
    return eq ? JNI_TRUE : JNI_FALSE;
#else
    (void)env; (void)a; (void)b;
    return JNI_FALSE;
#endif
}

extern "C" JNIEXPORT jint JNICALL
Java_org_obsandroid_port_NativeBridge_rustWsParseHeader(
    JNIEnv *env, jclass, jbyteArray hdr, jint len, jlong maxPayload, jboolean requireMasked, jlongArray outInfo)
{
#ifdef OBS_RUST_CORE
    if (!hdr || !outInfo || len <= 0 || env->GetArrayLength(outInfo) < 5) return -1;
    const jsize cap = env->GetArrayLength(hdr);
    const size_t n = size_t(len < cap ? len : cap);
    uint8_t local[16]{};
    const size_t copyLen = n < sizeof(local) ? n : sizeof(local);
    env->GetByteArrayRegion(hdr, 0, jsize(copyLen), reinterpret_cast<jbyte *>(local));
    const ObsRustWsHeader r = obs_rust_ws_parse_hdr(
        local, copyLen, maxPayload > 0 ? uint64_t(maxPayload) : 0ULL, requireMasked == JNI_TRUE);
    jlong info[5] = {
        jlong(r.opcode),
        jlong(r.fin),
        jlong(r.hdr_len),
        jlong(r.payload_len),
        jlong(int32_t(r.mask_le)),
    };
    env->SetLongArrayRegion(outInfo, 0, 5, info);
    return jint(r.status);
#else
    (void)env; (void)hdr; (void)len; (void)maxPayload; (void)requireMasked; (void)outInfo;
    return -2;
#endif
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_obsandroid_port_NativeBridge_rustPtzPelcoD(
    JNIEnv *env, jclass, jint addr, jint cmd1, jint cmd2, jint d1, jint d2)
{
#ifdef OBS_RUST_CORE
    uint8_t buf[8]{};
    const size_t n = obs_rust_ptz_pelco_d(
        int32_t(addr), uint8_t(cmd1 & 0xFF), uint8_t(cmd2 & 0xFF),
        uint8_t(d1 & 0xFF), uint8_t(d2 & 0xFF), buf, sizeof(buf));
    if (n == 0) return nullptr;
    jbyteArray out = env->NewByteArray(jsize(n));
    if (out) env->SetByteArrayRegion(out, 0, jsize(n), reinterpret_cast<const jbyte *>(buf));
    return out;
#else
    (void)env; (void)addr; (void)cmd1; (void)cmd2; (void)d1; (void)d2;
    return nullptr;
#endif
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_obsandroid_port_NativeBridge_rustPtzPelcoDMove(
    JNIEnv *env, jclass, jint addr, jfloat pan, jfloat tilt, jfloat zoom)
{
#ifdef OBS_RUST_CORE
    uint8_t buf[8]{};
    const size_t n = obs_rust_ptz_pelco_d_move(int32_t(addr), pan, tilt, zoom, buf, sizeof(buf));
    if (n == 0) return nullptr;
    jbyteArray out = env->NewByteArray(jsize(n));
    if (out) env->SetByteArrayRegion(out, 0, jsize(n), reinterpret_cast<const jbyte *>(buf));
    return out;
#else
    (void)env; (void)addr; (void)pan; (void)tilt; (void)zoom;
    return nullptr;
#endif
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_obsandroid_port_NativeBridge_rustPtzViscaWrapUdp(JNIEnv *env, jclass, jint seq, jbyteArray payload)
{
#ifdef OBS_RUST_CORE
    if (!payload) return nullptr;
    const jsize plen = env->GetArrayLength(payload);
    if (plen <= 0 || plen > 64) return nullptr;
    uint8_t src[64]{};
    uint8_t dst[72]{};
    env->GetByteArrayRegion(payload, 0, plen, reinterpret_cast<jbyte *>(src));
    const size_t n = obs_rust_ptz_visca_wrap_udp(uint32_t(seq), src, size_t(plen), dst, sizeof(dst));
    if (n == 0) return nullptr;
    jbyteArray out = env->NewByteArray(jsize(n));
    if (out) env->SetByteArrayRegion(out, 0, jsize(n), reinterpret_cast<const jbyte *>(dst));
    return out;
#else
    (void)env; (void)seq; (void)payload;
    return nullptr;
#endif
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_obsandroid_port_NativeBridge_rustParseTwitchIrc(
    JNIEnv *env, jclass, jbyteArray lineBytes, jint len, jintArray outMeta)
{
#ifdef OBS_RUST_CORE
    if (!lineBytes || !outMeta || len < 12 || env->GetArrayLength(outMeta) < 12) return JNI_FALSE;
    const jsize cap = env->GetArrayLength(lineBytes);
    const size_t n = size_t(len < cap ? len : cap);
    jbyte *src = env->GetByteArrayElements(lineBytes, nullptr);
    if (!src) return JNI_FALSE;
    const ObsRustTwitchMsg m = obs_rust_parse_twitch_irc(reinterpret_cast<const uint8_t *>(src), n);
    env->ReleaseByteArrayElements(lineBytes, src, JNI_ABORT);
    if (!m.valid) return JNI_FALSE;
    jint meta[12] = {
        jint(m.valid),
        jint(m.badge_kind),
        jint(m.has_color),
        jint(m.color_argb),
        jint(m.author_off),
        jint(m.author_len),
        jint(m.text_off),
        jint(m.text_len),
        jint(m.id_off),
        jint(m.id_len),
        jint(m.emotes_off),
        jint(m.emotes_len),
    };
    env->SetIntArrayRegion(outMeta, 0, 12, meta);
    return JNI_TRUE;
#else
    (void)env; (void)lineBytes; (void)len; (void)outMeta;
    return JNI_FALSE;
#endif
}

extern "C" JNIEXPORT jint JNICALL
Java_org_obsandroid_port_NativeBridge_rustParseHexColor(
    JNIEnv *env, jclass, jbyteArray hexBytes, jint fallbackArgb)
{
#ifdef OBS_RUST_CORE
    if (!hexBytes) return fallbackArgb;
    const jsize len = env->GetArrayLength(hexBytes);
    if (len <= 0 || len > 32) return fallbackArgb;
    uint8_t buf[32]{};
    env->GetByteArrayRegion(hexBytes, 0, len, reinterpret_cast<jbyte *>(buf));
    return jint(obs_rust_parse_hex_color(buf, size_t(len), uint32_t(fallbackArgb)));
#else
    (void)env; (void)hexBytes;
    return fallbackArgb;
#endif
}
