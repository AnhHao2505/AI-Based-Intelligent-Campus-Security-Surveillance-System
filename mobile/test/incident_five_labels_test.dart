import 'package:flutter_test/flutter_test.dart';
import 'package:guard_mobile_app/features/incident/models/incident_model.dart';

// Quyết định 03/11: 5 nhãn sự cố; sai khung giờ tính như vào trái phép; vẫn hiển thị đúng tên cũ chưa migrate.
IncidentModel _incident(String eventType) =>
    IncidentModel(id: eventType, cameraCode: 'CAM-001', eventType: eventType, status: 'NEW');

void main() {
  group('5 nhãn sự cố (03/11)', () {
    test('nhãn mới có trọng số và chữ hiển thị đúng', () {
      expect(_incident('UNAUTHORIZED_PERSON').severityWeight, equals(3));
      expect(_incident('UNAUTHORIZED_PERSON').eventTypeDisplay, equals('Không có quyền'));

      expect(_incident('PERSON_INTRUSION').severityWeight, equals(2));
      expect(_incident('PERSON_INTRUSION').eventTypeDisplay, equals('Đột nhập sau giờ hoạt động'));

      expect(_incident('SUSPICIOUS_MOVING_OBJECT').severityWeight, equals(2));
      expect(_incident('SUSPICIOUS_MOVING_OBJECT').eventTypeDisplay, equals('Vật thể chuyển động bất thường'));

      expect(_incident('UNKNOWN_PERSON').severityWeight, equals(1));
      expect(_incident('UNKNOWN_PERSON').eventTypeDisplay, equals('Đối tượng không xác định'));

      expect(_incident('FACE_SPOOF').severityWeight, equals(3));
      expect(_incident('FACE_SPOOF').eventTypeDisplay, equals('Giả mạo khuôn mặt'));

      expect(_incident('AUTHORIZED_PERSON').eventTypeDisplay, equals('Hợp lệ'));
    });

    test('sai khung giờ (tên cũ) tính và hiển thị như không có quyền', () {
      expect(_incident('ACCESS_OUT_OF_TIME').severityWeight, equals(3));
      expect(_incident('ACCESS_OUT_OF_TIME').eventTypeDisplay, equals('Không có quyền'));
    });

    test('tên cũ vẫn ra cùng nhãn với tên mới', () {
      expect(_incident('INTRUSION').eventTypeDisplay, equals(_incident('PERSON_INTRUSION').eventTypeDisplay));
      expect(_incident('UNAUTHORIZED_ACCESS').eventTypeDisplay, equals(_incident('UNAUTHORIZED_PERSON').eventTypeDisplay));
      expect(_incident('SUSPICIOUS_MOTION').eventTypeDisplay, equals(_incident('SUSPICIOUS_MOVING_OBJECT').eventTypeDisplay));
    });
  });

  group('ANIMAL_INTRUSION', () {
    test('hiển thị nhãn tiếng Việt cùng web', () {
      expect(
        _incident('ANIMAL_INTRUSION').eventTypeDisplay,
        'Động vật xâm nhập khu vực',
      );
    });

    test('dùng severity từ backend và dự phòng MEDIUM khi thiếu', () {
      for (final (severity, weight) in [
        ('CRITICAL', 3),
        ('HIGH', 2),
        ('MEDIUM', 1),
        (null, 1),
      ]) {
        final incident = IncidentModel.fromJson({
          'eventType': 'ANIMAL_INTRUSION',
          'severity': severity,
        });
        expect(incident.severityWeight, weight, reason: 'severity=$severity');
        expect(incident.severityLevel, weight, reason: 'severity=$severity');
      }
    });
  });
}
