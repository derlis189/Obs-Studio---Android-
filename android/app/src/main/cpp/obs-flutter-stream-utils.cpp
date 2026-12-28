// SPDX-License-Identifier: GPL-2.0-or-later
#include "obs-flutter-stream-utils.h"
#ifdef OBS_RUST_CORE
#include "android-rust-core.h"
#endif
#include <obs.h>
#include <algorithm>
#include <cctype>

std::string obs_flutter_trim_whitespace(const std::string &raw)
{
    size_t start = 0;
    while (start < raw.size() && std::isspace(static_cast<unsigned char>(raw[start]))) ++start;
    size_t end = raw.size();
    while (end > start && std::isspace(static_cast<unsigned char>(raw[end - 1]))) --end;
    return raw.substr(start, end - start);
}

std::string obs_flutter_normalize_stream_server(const std::string &raw)
{
#ifdef OBS_RUST_CORE
    if (raw.empty()) return {};
    std::string out(raw.size() + 32, '\0');
    const size_t n = obs_rust_normalize_stream_server(
        reinterpret_cast<const uint8_t *>(raw.data()), raw.size(),
        reinterpret_cast<uint8_t *>(out.data()), out.size());
    out.resize(n);
    return out;
#else
    std::string s = obs_flutter_trim_whitespace(raw);
    if (s.empty()) return s;
    std::string lower = s;
    for (char &c : lower) c = char(std::tolower(static_cast<unsigned char>(c)));
    if (lower == "rtmps://a.rtmp.youtube.com/live2" ||
        lower == "rtmps://a.rtmp.youtube.com/live2/" ||
        lower == "rtmps://a.rtmp.youtube.com:443/live2" ||
        lower == "rtmps://a.rtmp.youtube.com:443/live2/" ||
        lower == "rtmps://a.rtmps.youtube.com/live2") {
        return "rtmps://a.rtmps.youtube.com:443/live2";
    }
    const std::string ytBackupPrefix = "rtmps://b.rtmp.youtube.com/";
    if (lower.rfind(ytBackupPrefix, 0) == 0) {
        return "rtmps://b.rtmps.youtube.com:443/" + s.substr(ytBackupPrefix.size());
    }
    if (lower == "rtmps://live.twitch.tv/app" || lower == "rtmps://live.twitch.tv/app/") {
        return "rtmps://live.twitch.tv:443/app";
    }
    if (lower == "rtmps://fa723fc1b171.global-contribute.live-video.net/app" ||
        lower == "rtmps://fa723fc1b171.global-contribute.live-video.net/app/") {
        return "rtmps://fa723fc1b171.global-contribute.live-video.net:443/app";
    }
    return s;
#endif
}

std::string obs_flutter_infer_platform_from_server(const std::string &server,
                                                   const std::string &savedService)
{
    auto contains_ci = [](const std::string &hay, const char *needle) {
        std::string h = hay, n = needle;
        std::transform(h.begin(), h.end(), h.begin(), ::tolower);
        std::transform(n.begin(), n.end(), n.begin(), ::tolower);
        return h.find(n) != std::string::npos;
    };
    if (contains_ci(server, "hls://")) return "hls_lan";
    if (contains_ci(server, "http_upload_hls") ||
        (server.size() > 5 && contains_ci(server.substr(server.size() - 5), ".m3u8"))) return "hls";
    if (contains_ci(server, "srt://")) return "srt";
    if (contains_ci(server, "rist://")) return "rist";
    if (contains_ci(server, "whip://") || contains_ci(server, "https://") || contains_ci(server, "http://") ||
        contains_ci(savedService, "whip")) return "whip";
    if (contains_ci(server, "youtube.com") || contains_ci(savedService, "youtube")) return "youtube";
    if (contains_ci(server, "twitch.tv") || contains_ci(savedService, "twitch")) return "twitch";
    if (contains_ci(server, "facebook.com") || contains_ci(savedService, "facebook")) return "facebook";
    if (contains_ci(server, "live-video.net") || contains_ci(server, "kick") || contains_ci(savedService, "kick")) return "kick";
    if (contains_ci(server, "tiktok") || contains_ci(savedService, "tiktok")) return "tiktok";
    return "custom_rtmp";
}

bool obs_flutter_validate_stream_endpoint(const std::string &server,
                                          const std::string &key,
                                          const std::string &platform,
                                          std::string &errOut)
{
#ifdef OBS_RUST_CORE
    const int32_t rc = obs_rust_validate_stream_endpoint(
        reinterpret_cast<const uint8_t *>(server.data()), server.size(),
        reinterpret_cast<const uint8_t *>(key.data()), key.size(),
        reinterpret_cast<const uint8_t *>(platform.data()), platform.size(),
        true);
    switch (rc) {
        case 0: return true;
        case 1:
            errOut = "Falta configurar el servidor de transmisión. Configura el servidor y la clave en Emisión antes de transmitir.";
            return false;
        case 2:
            errOut = "La URL del servidor no es válida. Debe iniciar con rtmp://, rtmps://, srt://, rist://, hls:// o https:// (WHIP/HLS).";
            return false;
        case 3:
            errOut = "La URL del servidor está incompleta. Escribe la dirección completa (ej. rtmps://servidor/app).";
            return false;
        case 4:
        default:
            errOut = "Falta la clave de transmisión (Stream Key). Ingresa tu clave en Emisión antes de transmitir.";
            return false;
    }
#else
    if (platform == "hls_lan") return true;
    if (server.empty()) {
        errOut = "Falta configurar el servidor de transmisión. Configura el servidor y la clave en Emisión antes de transmitir.";
        return false;
    }
    const bool isSrt = (server.rfind("srt://", 0) == 0);
    const bool isRist = (server.rfind("rist://", 0) == 0);
    const bool isHls = (server.rfind("hls://", 0) == 0 ||
                        server.find("http_upload_hls") != std::string::npos ||
                        (server.size() > 5 && server.rfind(".m3u8") == server.size() - 5));
    const bool isWhip = !isHls && (server.rfind("whip://", 0) == 0 ||
                         server.rfind("https://", 0) == 0 ||
                         server.rfind("http://", 0) == 0);
    const bool isRtmp = (server.rfind("rtmp://", 0) == 0 || server.rfind("rtmps://", 0) == 0);
    if (server.rfind("hls://", 0) == 0) return true;
    if (!isRtmp && !isSrt && !isRist && !isWhip && !isHls) {
        errOut = "La URL del servidor no es válida. Debe iniciar con rtmp://, rtmps://, srt://, rist://, hls:// o https:// (WHIP/HLS).";
        return false;
    }
    const size_t schemePos = server.find("://");
    const std::string rest = (schemePos != std::string::npos) ? server.substr(schemePos + 3) : std::string{};
    const size_t slashPos = rest.find('/');
    const std::string host = (slashPos == std::string::npos) ? rest : rest.substr(0, slashPos);
    if (host.empty() || host.find_first_of(" \t\r\n") != std::string::npos) {
        errOut = "La URL del servidor está incompleta. Escribe la dirección completa (ej. rtmps://servidor/app).";
        return false;
    }
    if (isRtmp && key.empty()) {
        const bool knownKeyRequiredPlatform =
            (platform == "youtube" || platform == "facebook" || platform == "twitch" ||
             platform == "kick" || platform == "tiktok");
        int segments = 0;
        if (slashPos != std::string::npos) {
            size_t i = slashPos + 1;
            while (i < rest.size()) {
                while (i < rest.size() && rest[i] == '/') ++i;
                if (i >= rest.size()) break;
                ++segments;
                while (i < rest.size() && rest[i] != '/') ++i;
            }
        }
        const bool endsWithSlash = (!server.empty() && server.back() == '/');
        if (knownKeyRequiredPlatform || endsWithSlash || segments < 2) {
            errOut = "Falta la clave de transmisión (Stream Key). Ingresa tu clave en Emisión antes de transmitir.";
            return false;
        }
    }
    return true;
#endif
}

std::string obs_flutter_describe_stream_stop_code(int64_t code)
{
    switch (code) {
        case OBS_OUTPUT_BAD_PATH:
            return "URL del servidor o ruta de transmisión inválida. Verifica el servidor y la clave en Emisión.";
        case OBS_OUTPUT_CONNECT_FAILED:
            return "No se pudo conectar con el servidor de transmisión. Verifica tu conexión a internet, la URL del servidor y la clave.";
        case OBS_OUTPUT_INVALID_STREAM:
            return "El servidor rechazó la transmisión. Verifica que tu clave de stream sea correcta, esté vigente y que tu canal esté habilitado para transmitir en vivo.";
        case OBS_OUTPUT_DISCONNECTED:
            return "Se perdió la conexión con el servidor de transmisión.";
        case OBS_OUTPUT_UNSUPPORTED:
            return "El servidor o codificador no admite el formato configurado (prueba H.264 con audio AAC).";
        case OBS_OUTPUT_NO_SPACE:
            return "Espacio insuficiente en el dispositivo.";
        case OBS_OUTPUT_ENCODE_ERROR:
            return "Error en el codificador de video o audio. Prueba bajar el bitrate/resolución o cambiar de codificador.";
        case OBS_OUTPUT_HDR_DISABLED:
            return "El servidor o códec seleccionado no soporta transmisión HDR.";
        case OBS_OUTPUT_ERROR:
        default:
            return "Error al iniciar o mantener la transmisión (código " + std::to_string(code) + "). Verifica servidor, clave y conexión.";
    }
}
