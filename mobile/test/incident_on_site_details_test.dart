import 'package:flutter_test/flutter_test.dart';
import 'package:guard_mobile_app/features/incident/models/incident_model.dart';
import 'package:guard_mobile_app/features/incident/widgets/incident_on_site_details.dart';
import 'package:material_ui/material_ui.dart';

void main() {
  testWidgets('shows the camera code, legacy ID, or unknown label', (
    tester,
  ) async {
    final incident = IncidentModel.fromJson({
      'eventType': 'ANIMAL_INTRUSION',
      'relatedEvents': [
        {'id': 'first', 'cameraCode': 'CAM-012', 'cameraId': 'first-camera-id'},
        {'id': 'second', 'cameraId': 'legacy-camera-id'},
        {'id': 'third'},
      ],
    });

    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(body: IncidentOnSiteDetails(incident: incident)),
      ),
    );

    expect(find.text('Camera · CAM-012'), findsOneWidget);
    expect(find.text('Camera · first-camera-id'), findsNothing);
    expect(find.text('Camera · legacy-camera-id'), findsOneWidget);
    expect(find.text('Camera · Chưa rõ'), findsOneWidget);
  });
}
