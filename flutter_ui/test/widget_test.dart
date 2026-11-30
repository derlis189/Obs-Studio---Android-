import 'package:flutter_test/flutter_test.dart';
import 'package:obs_flutter_ui/main.dart';

void main() {
  testWidgets('OBS Mobile Studio renders shell', (WidgetTester tester) async {
    await tester.pumpWidget(const ObsMobileStudioApp());
    expect(find.text('OBS Studio'), findsOneWidget);
  });
}
