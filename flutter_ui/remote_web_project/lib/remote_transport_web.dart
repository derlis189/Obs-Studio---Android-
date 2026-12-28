// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:convert';
// ignore: avoid_web_libraries_in_flutter, deprecated_member_use
import 'dart:html' as html;
import 'dart:typed_data';

import 'remote_transport.dart';

class BrowserObsRemoteTransport implements ObsRemoteTransport {
  static const _tokenKey = 'obs_remote_token';
  static const _legacyTokenKey = 'tcstudio_token';
  static const _qualityKey = 'obs_remote_stream_quality';

  @override
  String resolveInitialToken() {
    final direct = Uri.base.queryParameters['token'];
    if (direct != null && direct.trim().isNotEmpty) {
      persistToken(direct.trim());
      return direct.trim();
    }
    try {
      final hash = html.window.location.hash;
      final match = RegExp(r'(?:^#|&|\?)token=([^&]+)').firstMatch(hash);
      if (match != null) {
        final t = Uri.decodeComponent(match.group(1) ?? '').trim();
        if (t.isNotEmpty) {
          persistToken(t);
          return t;
        }
      }
    } catch (_) {}
    try {
      final search = html.window.location.search ?? '';
      if (search.isNotEmpty) {
        final params = Uri.splitQueryString(
          search.startsWith('?') ? search.substring(1) : search,
        );
        final t = params['token'];
        if (t != null && t.trim().isNotEmpty) {
          persistToken(t.trim());
          return t.trim();
        }
      }
    } catch (_) {}
    try {
      for (final key in [_tokenKey, _legacyTokenKey]) {
        final s = html.window.sessionStorage[key];
        if (s != null && s.trim().isNotEmpty) return s.trim();
        final l = html.window.localStorage[key];
        if (l != null && l.trim().isNotEmpty) return l.trim();
      }
    } catch (_) {}
    return '';
  }

  @override
  void persistToken(String token) {
    if (token.trim().isEmpty) return;
    try {
      html.window.sessionStorage[_tokenKey] = token.trim();
      html.window.localStorage[_tokenKey] = token.trim();
    } catch (_) {}
  }

  @override
  String loadSavedQuality() {
    try {
      final q = html.window.localStorage[_qualityKey];
      if (q == 'low' || q == 'medium' || q == 'high') return q!;
    } catch (_) {}
    return 'medium';
  }

  @override
  void saveQuality(String quality) {
    try {
      html.window.localStorage[_qualityKey] = quality;
    } catch (_) {}
  }

  @override
  Future<dynamic> requestJson(
    String path, {
    required String token,
    String method = 'GET',
    Map<String, Object?>? body,
    Map<String, String>? query,
  }) async {
    final params = <String, String>{
      ...?query,
      '_t': '${DateTime.now().millisecondsSinceEpoch}',
    };
    final uri = Uri.base.resolve(path).replace(queryParameters: params);
    final req = await html.HttpRequest.request(
      uri.toString(),
      method: method,
      sendData: body == null ? null : jsonEncode(body),
      requestHeaders: {
        if (token.isNotEmpty) 'X-Obs-Token': token,
        if (body != null) 'Content-Type': 'application/json',
      },
      responseType: 'text',
    );
    final status = req.status ?? 0;
    final text = req.responseText ?? '';
    if (status < 200 || status >= 300) {
      var message = text;
      try {
        final parsed = jsonDecode(text);
        if (parsed is Map) {
          message = '${parsed['error'] ?? parsed['message'] ?? text}';
        }
      } catch (_) {}
      throw StateError(message.isNotEmpty ? message : 'HTTP $status');
    }
    if (text.isEmpty) return null;
    return jsonDecode(text);
  }

  @override
  Future<Uint8List?> fetchProgramFrame({
    required String token,
    required String quality,
  }) async {
    final uri = Uri.base.resolve('/api/program.jpg').replace(
      queryParameters: {
        'quality': quality,
        '_t': '${DateTime.now().millisecondsSinceEpoch}',
      },
    );
    final req = await html.HttpRequest.request(
      uri.toString(),
      method: 'GET',
      responseType: 'arraybuffer',
      requestHeaders: {
        if (token.isNotEmpty) 'X-Obs-Token': token,
        'Cache-Control': 'no-cache',
      },
    );
    if (req.status == 200 && req.response != null) {
      final res = req.response;
      if (res is ByteBuffer) return res.asUint8List();
      if (res is Uint8List) return res;
    }
    return null;
  }
}
