// SPDX-License-Identifier: GPL-2.0-or-later
import 'package:flutter/material.dart';

import 'obs_remote_web_app.dart';
import 'remote_transport_web.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(ObsRemoteWebApp(transport: BrowserObsRemoteTransport()));
}
