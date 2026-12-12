import 'package:flutter_test/flutter_test.dart';
import 'package:guard_mobile_app/features/incident/models/incident_model.dart';
import 'package:guard_mobile_app/features/incident/models/incident_on_site.dart';

void main() {
  test('parses IncidentDetailResponse with arrival and related evidence', () {
    final incident = IncidentModel.fromJson({
      'id': '7bb5d48a-a22b-4f6e-b12e-a83bbd008a84',
      'eventType': 'SUSPICIOUS_MOVING_OBJECT',
      'status': 'CLAIMED',
      'requiresOnSite': true,
      'onSiteAt': '2026-12-12T22:15:00+07:00',
      'onSiteByName': 'Bảo vệ An',
      'onSiteMethod': 'MANUAL',
      'onSiteManualReason': 'BACKLIGHT',
      'onSiteManualImageKey': 'camera/evidence.jpg',
      'onSiteCrosscheck': 'PERSON_SEEN',
      'falseAlarmReason': 'LIGHTING',
      'relatedEvents': [
        {
          'id': 'e26e98c1-280b-4dd9-baf3-07667b81a105',
          'eventId': 'edge-1',
          'eventType': 'UNKNOWN_PERSON',
          'cameraId': 'ab9cc0d7-244c-4040-8f26-865488524604',
          'occurredAt': '2026-12-12T22:16:00+07:00',
          'snapshotKey': 'camera/frame 1.jpg',
          'cameraCode': 'CAM-012',
        },
      ],
    });

    expect(incident.requiresOnSite, isTrue);
    expect(incident.needsOnSite, isFalse);
    expect(incident.onSiteAt, DateTime.utc(2026, 12, 12, 15, 15));
    expect(incident.onSiteByName, 'Bảo vệ An');
    expect(incident.onSiteMethod, 'MANUAL');
    expect(incident.onSiteManualReason, 'BACKLIGHT');
    expect(incident.onSiteCrosscheck, 'PERSON_SEEN');
    expect(incident.falseAlarmReason, 'LIGHTING');
    final copy = IncidentModel.fromJson(incident.copyWith().toJson());
    expect(copy.onSiteManualImageKey, 'camera/evidence.jpg');
    expect(copy.relatedEvents.single.toJson(), {
      'id': 'e26e98c1-280b-4dd9-baf3-07667b81a105',
      'eventId': 'edge-1',
      'eventType': 'UNKNOWN_PERSON',
      'cameraId': 'ab9cc0d7-244c-4040-8f26-865488524604',
      'occurredAt': '2026-12-12T15:16:00.000Z',
      'snapshotKey': 'camera/frame 1.jpg',
      'cameraCode': 'CAM-012',
    });
    expect(
      incidentEvidencePath(copy.relatedEvents.single.snapshotKey),
      '/api/media/security-evidence/camera/frame%201.jpg',
    );
  });

  test('older responses without G2 fields remain valid', () {
    final incident = IncidentModel.fromJson({'eventType': 'UNKNOWN_PERSON'});
    expect(incident.needsOnSite, isFalse);
    expect(incident.relatedEvents, isEmpty);
    expect(incident.onSiteCrosscheck, isNull);
  });
}
