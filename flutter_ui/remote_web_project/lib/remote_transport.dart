// SPDX-License-Identifier: GPL-2.0-or-later
import 'dart:typed_data';

/// Platform-neutral transport so the Flutter Web remote UI can be both
/// compiled for browsers and tested headlessly in `flutter test`.
abstract class ObsRemoteTransport {
  String resolveInitialToken();
  void persistToken(String token);
  String loadSavedQuality();
  void saveQuality(String quality);

  Future<dynamic> requestJson(
    String path, {
    required String token,
    String method = 'GET',
    Map<String, Object?>? body,
    Map<String, String>? query,
  });

  Future<Uint8List?> fetchProgramFrame({
    required String token,
    required String quality,
  });
}
