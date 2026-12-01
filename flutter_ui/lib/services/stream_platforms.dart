// SPDX-License-Identifier: GPL-2.0-or-later
import 'package:flutter/material.dart';

class StreamPlatformPreset {
  final String id;
  final String label;
  final String defaultServer;
  final Color accent;
  final IconData icon;

  const StreamPlatformPreset({
    required this.id,
    required this.label,
    required this.defaultServer,
    required this.accent,
    required this.icon,
  });
}

const List<StreamPlatformPreset> kStreamPlatforms = [
  StreamPlatformPreset(
    id: 'youtube',
    label: 'YouTube Live',
    defaultServer: 'rtmps://a.rtmp.youtube.com/live2',
    accent: Color(0xFFFF0000),
    icon: Icons.play_circle_filled_rounded,
  ),
  StreamPlatformPreset(
    id: 'facebook',
    label: 'Facebook Live',
    defaultServer: 'rtmps://live-api-s.facebook.com:443/rtmp/',
    accent: Color(0xFF1877F2),
    icon: Icons.public_rounded,
  ),
  StreamPlatformPreset(
    id: 'twitch',
    label: 'Twitch',
    defaultServer: 'rtmps://live.twitch.tv/app',
    accent: Color(0xFF9146FF),
    icon: Icons.live_tv_rounded,
  ),
  StreamPlatformPreset(
    id: 'kick',
    label: 'Kick',
    defaultServer: 'rtmps://fa723fc1b171.global-contribute.live-video.net/app',
    accent: Color(0xFF53FC18),
    icon: Icons.bolt_rounded,
  ),
  StreamPlatformPreset(
    id: 'tiktok',
    label: 'TikTok Live',
    defaultServer: 'rtmps://push-rtmp-l11-us.tiktokv.com/game',
    accent: Color(0xFFFE2C55),
    icon: Icons.music_video_rounded,
  ),
  StreamPlatformPreset(
    id: 'custom_rtmp',
    label: 'RTMP / RTMPS',
    defaultServer: 'rtmp://',
    accent: Color(0xFF38BDF8),
    icon: Icons.dns_rounded,
  ),
  StreamPlatformPreset(
    id: 'srt',
    label: 'SRT',
    defaultServer: 'srt://',
    accent: Color(0xFFF59E0B),
    icon: Icons.router_rounded,
  ),
];

StreamPlatformPreset presetForId(String id) {
  return kStreamPlatforms.firstWhere(
    (p) => p.id == id,
    orElse: () => kStreamPlatforms[5],
  );
}
