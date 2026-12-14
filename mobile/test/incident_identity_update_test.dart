import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:guard_mobile_app/core/network/api_client.dart';
import 'package:guard_mobile_app/features/incident/models/incident_model.dart';
import 'package:guard_mobile_app/features/incident/providers/incident_provider.dart';
import 'package:guard_mobile_app/features/incident/services/incident_service.dart';
import 'package:guard_mobile_app/features/incident/services/stomp_service.dart';
import 'package:shared_preferences/shared_preferences.dart';

/// V129: AI nhận ra mặt sau cảnh báo người lạ -> backend gửi /topic/incidents/updates kèm identityUpdate / identityNotice.
IncidentModel unknownIncident(String id) => IncidentModel.fromJson({
      'id': id,
      'cameraCode': 'CAM-001',
      'areaName': 'Phòng Lab 1',
      'building': 'ALPHA',
      'eventType': 'UNKNOWN_PERSON',
      'resolutionNotes': 'Vị trí: Phòng Lab 1',
      'detectedAt': DateTime.now().toUtc().toIso8601String(),
      'status': 'NEW',
    });

Future<void> settle() => Future<void>.delayed(const Duration(milliseconds: 20));

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  setUpAll(() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(SystemChannels.platform, (call) async => null);
  });

  late IncidentProvider provider;

  setUp(() {
    SharedPreferences.setMockInitialValues({});
    provider = IncidentProvider(incidentService: IncidentService(ApiClient()), stompService: StompService());
  });

  tearDown(() => provider.dispose());

  test('Tự đóng (AUTHORIZED): gỡ sự cố khỏi hàng đợi và hiện câu báo', () async {
    provider.receiveIncidentForTest(unknownIncident('inc-1'));
    await settle();

    provider.receiveUpdateForTest({
      'incidentId': 'inc-1',
      'status': 'RESOLVED_DISMISSED',
      'autoResolved': true,
      'identityUpdate': true,
      'resolvedByName': null,
      'identityNotice': 'Sự cố người lạ tại Phòng Lab 1 đã tự đóng: AI xác minh Minh (SE1) có quyền ra vào.',
    });
    await settle();

    expect(provider.alertQueue, isEmpty);
    expect(provider.peerClaimNotice, contains('đã tự đóng'));
  });

  test('UNAUTHORIZED: cập nhật loại và nội dung sự cố trong hàng đợi, giữ trạng thái NEW', () async {
    provider.receiveIncidentForTest(unknownIncident('inc-2'));
    await settle();

    provider.receiveUpdateForTest({
      'incidentId': 'inc-2',
      'identityUpdate': true,
      'eventType': 'UNAUTHORIZED_PERSON',
      'imageUrl': 'security-evidence/2026-11-17/CAM-001/IDENTITY_UPDATE_Track1403_122335.jpg',
      'resolutionNotes': 'Tên: Minh (SE1)\nLý do: Cấp độ không đủ\nVị trí: Phòng Lab 1',
      'identityNotice': 'Sự cố tại Phòng Lab 1: AI nhận diện được Minh (SE1), không có quyền ra vào.',
    });
    await settle();

    final incident = provider.alertQueue.single;
    expect(incident.eventType, equals('UNAUTHORIZED_PERSON'));
    expect(incident.imageUrl, equals('security-evidence/2026-11-17/CAM-001/IDENTITY_UPDATE_Track1403_122335.jpg'));
    expect(incident.resolutionNotes, contains('Cấp độ không đủ'));
    expect(incident.isNew, isTrue);
    expect(provider.peerClaimNotice, contains('không có quyền'));
  });

  test('Sự cố không có trong máy này: không hiện câu báo', () async {
    provider.receiveUpdateForTest({
      'incidentId': 'inc-other',
      'status': 'RESOLVED_DISMISSED',
      'identityUpdate': true,
      'identityNotice': 'Sự cố người lạ tại Phòng Lab 2 đã tự đóng.',
    });
    await settle();

    expect(provider.peerClaimNotice, isNull);
  });

  test('Xoá sự cố tạm (DELETED / merged): gỡ khỏi hàng đợi, đánh dấu đã xoá và hiện câu báo', () async {
    provider.receiveIncidentForTest(unknownIncident('inc-del'));
    await settle();

    provider.receiveUpdateForTest({
      'incidentId': 'inc-del',
      'status': 'DELETED',
      'deleted': true,
      'autoResolved': true,
      'identityUpdate': true,
      'resolvedByName': null,
      'identityNotice': 'Sự cố người lạ tại Phòng Lab 1 đã bị xoá: AI xác minh Minh (SE1) có quyền ra vào.',
    });
    await settle();

    expect(provider.alertQueue, isEmpty);
    expect(provider.isIncidentDeleted('inc-del'), isTrue);
    expect(provider.peerClaimNotice, contains('đã bị xoá'));
  });

  test('Hiển thị AI tự đóng, kết quả tiếng Việt Bác bỏ và lọc bản ghi gộp', () {
    final aiAutoClosed = IncidentModel.fromJson({
      'id': 'inc-ai',
      'cameraCode': 'CAM-0013',
      'eventType': 'UNKNOWN_PERSON',
      'status': 'RESOLVED_DISMISSED',
      'outcome': 'DISMISSED',
      'resolvedByName': null,
      'resolutionNotes': 'Tự đóng: AI xác minh danh tính muộn, Phan Gia Anh (SE193839) có quyền ra vào.',
    });
    expect(aiAutoClosed.isAutoClosedByAi, isTrue);
    expect(aiAutoClosed.outcomeDisplay, equals('Bác bỏ'));
    expect(aiAutoClosed.resolvedSummaryText, equals('Hệ thống AI tự đóng (Bác bỏ)'));

    final guardDismissed = IncidentModel.fromJson({
      'id': 'inc-guard',
      'cameraCode': 'CAM-0013',
      'eventType': 'UNKNOWN_PERSON',
      'status': 'RESOLVED_DISMISSED',
      'outcome': 'DISMISSED',
      'resolvedByName': 'Trần Văn Bảo',
      'resolutionNotes': 'Nhầm',
    });
    expect(guardDismissed.isAutoClosedByAi, isFalse);
    expect(guardDismissed.resolvedSummaryText, equals('Đã giải quyết bởi Trần Văn Bảo (Bác bỏ)'));

    final mergedTemp = IncidentModel.fromJson({
      'id': 'inc-merged',
      'cameraCode': 'CAM-0013',
      'eventType': 'PERSON_INTRUSION',
      'status': 'RESOLVED_DISMISSED',
      'resolutionNotes': 'Đã gộp vào sự cố #d80a8afe-004d-4a22-ab0c-9a11842afcf5',
    });
    expect(mergedTemp.isMergedPlaceholder, isTrue);
  });
}
