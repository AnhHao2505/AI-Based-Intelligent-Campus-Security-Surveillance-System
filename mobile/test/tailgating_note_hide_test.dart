import 'package:flutter_test/flutter_test.dart';
import 'package:guard_mobile_app/features/incident/models/incident_model.dart';

IncidentModel _incident(String eventType, String? notes) {
  return IncidentModel(
    id: 'inc-1',
    cameraCode: 'CAM-0016',
    eventType: eventType,
    status: 'NEW',
    resolutionNotes: notes,
  );
}

void main() {
  test('displayResolutionNotes hides AI trigger text only for TAILGATING', () {
    expect(
      _incident('TAILGATING', 'Người nấp kín sau lưng người có quyền.')
          .displayResolutionNotes,
      isNull,
    );
    expect(
      _incident('TAILGATING', '[TAILGATING] Người tách ra từ sau người có quyền')
          .displayResolutionNotes,
      isNull,
    );
    expect(
      _incident(
        'TAILGATING',
        'Phát hiện người trà trộn sau người có quyền tại Phòng Demo 201.',
      ).displayResolutionNotes,
      isNull,
    );
    expect(
      _incident(
        'TAILGATING',
        'Người nấp kín sau lưng người có quyền.\nTự đóng: AI xác minh danh tính muộn.',
      ).displayResolutionNotes,
      'Tự đóng: AI xác minh danh tính muộn.',
    );
    expect(
      _incident(
        'TAILGATING',
        'Đã nhắc nhở sinh viên đi bám sát bạn để hỏi đường.',
      ).displayResolutionNotes,
      'Đã nhắc nhở sinh viên đi bám sát bạn để hỏi đường.',
    );
    expect(
      _incident(
        'ANIMAL_INTRUSION',
        'Phát hiện động vật xâm nhập khu vực',
      ).displayResolutionNotes,
      'Phát hiện động vật xâm nhập khu vực',
    );
    expect(
      _incident(
        'UNAUTHORIZED_PERSON',
        'Người nấp kín sau lưng người có quyền.',
      ).displayResolutionNotes,
      'Người nấp kín sau lưng người có quyền.',
    );
  });

  test('isAutoClosedByAi still reads raw resolutionNotes for TAILGATING', () {
    final inc = _incident(
      'TAILGATING',
      'Người nấp kín sau lưng người có quyền.\nTự đóng: AI xác minh danh tính muộn.',
    );
    expect(inc.isAutoClosedByAi, isTrue);
  });
}
