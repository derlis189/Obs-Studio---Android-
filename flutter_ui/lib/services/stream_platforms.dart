// SPDX-License-Identifier: GPL-2.0-or-later
import 'package:flutter/material.dart';

import '../l10n/app_l10n.dart';

class StreamPlatformPreset {
  final String id;
  final String label;
  final String defaultServer;
  final String serverHint;
  final Color accent;
  final IconData icon;

  const StreamPlatformPreset({
    required this.id,
    required this.label,
    required this.defaultServer,
    this.serverHint = 'rtmps://...',
    required this.accent,
    required this.icon,
  });

  String get localizedLabel => tr(label);

  String get localizedServerHint => tr(serverHint);

  /// True when the platform has a fixed/official ingest URL that the user can
  /// load with one tap (e.g. YouTube, Facebook, Twitch, Kick).
  bool get hasOfficialServer =>
      defaultServer.isNotEmpty &&
      defaultServer != 'rtmp://' &&
      defaultServer != 'srt://' &&
      defaultServer != 'rist://' &&
      defaultServer != 'https://';
}

const List<StreamPlatformPreset> kStreamPlatforms = [
  StreamPlatformPreset(
    id: 'youtube',
    label: 'YouTube Live',
    defaultServer: 'rtmps://a.rtmps.youtube.com:443/live2',
    serverHint: 'rtmps://a.rtmps.youtube.com:443/live2',
    accent: Color(0xFFFF0000),
    icon: Icons.play_circle_filled_rounded,
  ),
  StreamPlatformPreset(
    id: 'facebook',
    label: 'Facebook Live',
    defaultServer: 'rtmps://live-api-s.facebook.com:443/rtmp/',
    serverHint: 'rtmps://live-api-s.facebook.com:443/rtmp/',
    accent: Color(0xFF1877F2),
    icon: Icons.public_rounded,
  ),
  StreamPlatformPreset(
    id: 'twitch',
    label: 'Twitch',
    defaultServer: 'rtmps://live.twitch.tv:443/app',
    serverHint: 'rtmps://live.twitch.tv:443/app',
    accent: Color(0xFF9146FF),
    icon: Icons.live_tv_rounded,
  ),
  StreamPlatformPreset(
    id: 'kick',
    label: 'Kick',
    defaultServer: 'rtmps://fa723fc1b171.global-contribute.live-video.net:443/app',
    serverHint: 'rtmps://fa723fc1b171.global-contribute.live-video.net:443/app',
    accent: Color(0xFF53FC18),
    icon: Icons.bolt_rounded,
  ),
  StreamPlatformPreset(
    id: 'tiktok',
    label: 'TikTok Live',
    defaultServer: '',
    serverHint: 'Pegá la URL del servidor de TikTok LIVE Studio',
    accent: Color(0xFFFE2C55),
    icon: Icons.music_video_rounded,
  ),
  StreamPlatformPreset(
    id: 'custom_rtmp',
    label: 'RTMP / RTMPS',
    defaultServer: '',
    serverHint: 'rtmp:// o rtmps://servidor/app',
    accent: Color(0xFF38BDF8),
    icon: Icons.dns_rounded,
  ),
  StreamPlatformPreset(
    id: 'srt',
    label: 'SRT',
    defaultServer: '',
    serverHint: 'srt://host:puerto',
    accent: Color(0xFFF59E0B),
    icon: Icons.router_rounded,
  ),
  StreamPlatformPreset(
    id: 'rist',
    label: 'RIST',
    defaultServer: '',
    serverHint: 'rist://host:puerto?buffer=500',
    accent: Color(0xFF10B981),
    icon: Icons.settings_input_antenna_rounded,
  ),
  StreamPlatformPreset(
    id: 'whip',
    label: 'WHIP (WebRTC)',
    defaultServer: '',
    serverHint: 'https://servidor/whip (Bearer Token en Clave)',
    accent: Color(0xFF06B6D4),
    icon: Icons.speed_rounded,
  ),
  StreamPlatformPreset(
    id: 'hls',
    label: 'HLS (YouTube / HTTP)',
    defaultServer: '',
    serverHint: 'https://a.upload.youtube.com/http_upload_hls?cid=...&copy=0&file=master.m3u8',
    accent: Color(0xFFA855F7),
    icon: Icons.stream_rounded,
  ),
  StreamPlatformPreset(
    id: 'hls_lan',
    label: 'HLS Local (Wi-Fi LAN)',
    defaultServer: 'hls://local',
    serverHint: 'hls://local (reproducible en VLC/Safari vía LAN)',
    accent: Color(0xFF14B8A6),
    icon: Icons.wifi_tethering_rounded,
  ),
];

StreamPlatformPreset presetForId(String id) {
  return kStreamPlatforms.firstWhere(
    (p) => p.id == id,
    orElse: () => kStreamPlatforms[5],
  );
}

/// Repairs legacy/invalid preset URLs (e.g. YouTube RTMPS hostname mismatch on
/// `a.rtmp.youtube.com` instead of `a.rtmps.youtube.com:443`).
///
/// By default (`fillDefault: false`) empty strings remain empty so platforms
/// start blank the first time until the user loads or enters a server.
String normalizeStreamServer(
  String raw, {
  String? platformId,
  bool fillDefault = false,
}) {
  final s = raw.trim();
  if (s.isEmpty) {
    if (fillDefault && platformId != null) {
      final p = presetForId(platformId);
      if (p.hasOfficialServer) {
        return p.defaultServer;
      }
    }
    return '';
  }
  final lower = s.toLowerCase();
  if (lower == 'rtmps://a.rtmp.youtube.com/live2' ||
      lower == 'rtmps://a.rtmp.youtube.com/live2/' ||
      lower == 'rtmps://a.rtmp.youtube.com:443/live2' ||
      lower == 'rtmps://a.rtmp.youtube.com:443/live2/' ||
      lower == 'rtmps://a.rtmps.youtube.com/live2') {
    return 'rtmps://a.rtmps.youtube.com:443/live2';
  }
  if (lower.startsWith('rtmps://b.rtmp.youtube.com/')) {
    return 'rtmps://b.rtmps.youtube.com:443/${s.substring('rtmps://b.rtmp.youtube.com/'.length)}';
  }
  if (lower == 'rtmps://live.twitch.tv/app' ||
      lower == 'rtmps://live.twitch.tv/app/') {
    return 'rtmps://live.twitch.tv:443/app';
  }
  if (lower == 'rtmps://fa723fc1b171.global-contribute.live-video.net/app' ||
      lower == 'rtmps://fa723fc1b171.global-contribute.live-video.net/app/') {
    return 'rtmps://fa723fc1b171.global-contribute.live-video.net:443/app';
  }
  return s;
}

/// Validates a streaming destination before invoking native libobs so the user
/// immediately receives a clear Spanish reason instead of silent failure.
String? validateStreamEndpoint({
  required String server,
  required String key,
  String platformId = 'custom_rtmp',
  bool allowSrtAndWhip = true,
}) {
  final srv = server.trim();
  final ky = key.trim();
  if (srv.isEmpty) {
    return tr(
      'Falta configurar el servidor de transmisión. Ingresa la URL y la clave antes de transmitir.',
    );
  }
  final lower = srv.toLowerCase();
  final isRtmp = lower.startsWith('rtmp://') || lower.startsWith('rtmps://');
  final isRist = lower.startsWith('rist://');
  final isSrt = lower.startsWith('srt://');
  final isHls = lower.startsWith('hls://') || platformId == 'hls_lan' || lower.endsWith('.m3u8') || lower.contains('http_upload_hls');
  final isWhip =
      lower.startsWith('whip://') ||
      lower.startsWith('https://') ||
      lower.startsWith('http://');

  if (isHls) return null;
  final schemeOk =
      isRtmp || isRist || (allowSrtAndWhip && (isSrt || isWhip));
  if (!schemeOk) {
    return allowSrtAndWhip
        ? tr(
            'La URL del servidor no es válida. Debe empezar con rtmp://, rtmps://, srt://, rist:// o https://.',
          )
        : tr(
            'La URL del servidor no es válida. Debe empezar con rtmp://, rtmps:// o rist://.',
          );
  }

  final schemeIdx = srv.indexOf('://');
  final rest = schemeIdx >= 0 ? srv.substring(schemeIdx + 3) : '';
  final slashIdx = rest.indexOf('/');
  final host = slashIdx >= 0 ? rest.substring(0, slashIdx) : rest;
  if (host.isEmpty || RegExp(r'\s').hasMatch(host)) {
    return tr(
      'La URL del servidor está incompleta. Escribe la dirección completa (ej. rtmps://servidor/app).',
    );
  }

  if (isRtmp && ky.isEmpty) {
    const knownKeyPlatforms = {
      'youtube',
      'facebook',
      'twitch',
      'kick',
      'tiktok',
    };
    final segments = slashIdx >= 0
        ? rest
              .substring(slashIdx + 1)
              .split('/')
              .where((seg) => seg.isNotEmpty)
              .length
        : 0;
    if (knownKeyPlatforms.contains(platformId) ||
        srv.endsWith('/') ||
        segments < 2) {
      return tr(
        'Falta la clave de transmisión (Stream Key). Ingresa tu clave antes de transmitir.',
      );
    }
  }
  return null;
}

/// Formats raw libobs / librtmp / validator errors into clear Spanish user copy
/// with actionable troubleshooting advice.
({String title, String message, String hint}) formatStreamError(
  String rawError,
) {
  final msg = rawError.trim();
  final lower = msg.toLowerCase();

  if (lower.contains('falta la clave') ||
      lower.contains('stream key') ||
      lower.contains('chave de transmissão') ||
      lower.contains('chave de stream')) {
    return (
      title: tr('Falta la clave de transmisión'),
      message: trDynamic(msg),
      hint: tr(
        'Abre Emisión, pega la clave (Stream Key) de tu plataforma y vuelve a intentar.',
      ),
    );
  }
  if (lower.contains('falta configurar') ||
      lower.contains('sin servidor') ||
      lower.contains('url del servidor') ||
      lower.contains('server url') ||
      lower.contains('streaming server') ||
      lower.contains('url do servidor') ||
      lower.contains('servidor de transmissão') ||
      lower.contains('bad path') ||
      lower.contains('invalid path')) {
    return (
      title: tr('Servidor de transmisión inválido'),
      message: msg.isNotEmpty
          ? trDynamic(msg)
          : tr(
              'La dirección del servidor de transmisión es inválida o está incompleta.',
            ),
      hint: tr(
        'Revisa que la URL comience con rtmps:// o rtmp:// y no tenga espacios extra.',
      ),
    );
  }
  if (lower.contains('invalid stream') ||
      lower.contains('rechazó la transmisión') ||
      lower.contains('rejected') ||
      lower.contains('rejeit') ||
      lower.contains('unauthorized') ||
      lower.contains('403') ||
      lower.contains('401') ||
      lower.contains('publish') && lower.contains('reject')) {
    return (
      title: tr('Clave o canal rechazado por el servidor'),
      message: trDynamic(msg),
      hint: tr(
        'Verifica que la clave de emisión sea correcta, no haya expirado y que tu cuenta tenga habilitadas las transmisiones en vivo.',
      ),
    );
  }
  if (lower.contains('codificador') ||
      lower.contains('encoder') ||
      lower.contains('mediacodec')) {
    return (
      title: tr('Error del codificador de video/audio'),
      message: trDynamic(msg),
      hint: tr(
        'Prueba usar H.264 (MediaCodec GPU), bajar el bitrate o usar 1080p/720p a 30 FPS.',
      ),
    );
  }
  if (lower.contains('connect') ||
      lower.contains('conectar') ||
      lower.contains('timeout') ||
      lower.contains('timed out') ||
      lower.contains('dns') ||
      lower.contains('host') ||
      lower.contains('socket') ||
      lower.contains('tls') ||
      lower.contains('ssl') ||
      lower.contains('disconnected') ||
      lower.contains('perdió la conexión') ||
      lower.contains('connection lost') ||
      lower.contains('perdeu a conexão')) {
    return (
      title: tr('No se pudo conectar al servidor'),
      message: trDynamic(msg),
      hint: tr(
        'Comprueba tu conexión a internet (Wi-Fi / datos), la URL del servidor y que tu clave de stream esté vigente.',
      ),
    );
  }
  return (
    title: tr('Problema al transmitir'),
    message: msg.isNotEmpty
        ? trDynamic(msg)
        : tr('La transmisión se detuvo de forma inesperada.'),
    hint: tr(
      'Verifica el servidor, la clave de transmisión y tu conexión a internet.',
    ),
  );
}
