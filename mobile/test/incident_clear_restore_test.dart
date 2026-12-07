import 'dart:convert';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:guard_mobile_app/core/network/api_client.dart';
import 'package:guard_mobile_app/features/incident/models/incident_model.dart';
import 'package:guard_mobile_app/features/incident/providers/incident_provider.dart';
import 'package:guard_mobile_app/features/incident/services/incident_service.dart';
import 'package:guard_mobile_app/features/incident/services/stomp_service.dart';
import 'package:shared_preferences/shared_preferences.dart';

class _FakeIncidentService extends IncidentService {
  List<IncidentModel> activeIncidents = [];

  _FakeIncidentService() : super(ApiClient());

  @override
  Future<List<IncidentModel>> getActiveIncidents({String? building}) async {
    return activeIncidents;
  }
}

IncidentModel _makeIncident(String id) {
  return IncidentModel(
    id: id,
    cameraCode: 'CAM-001',
    cameraName: 'Cam 1',
    areaId: 'area-1',
    areaName: 'KT Điện',
    building: 'Tòa Epsilon',
    eventType: 'UNKNOWN_PERSON',
    status: 'NEW',
    detectedAt: DateTime(2026, 12, 2, 9, 0),
  );
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  const notifChannel = MethodChannel('dexterous.com/flutter/local_notifications');

  setUp(() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(notifChannel, (call) async => null);
    SharedPreferences.setMockInitialValues({
      'guard_user_data': jsonEncode({
        'id': 'guard-1',
        'email': 'guard.an@fpt.edu.vn',
        'fullName': 'Nguyễn Văn An',
        'role': 'GUARD',
      }),
    });
  });

  tearDown(() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(notifChannel, null);
  });

  test('clearAlerts hides alerts across reloads and restoreClearedAlerts brings them back', () async {
    final service = _FakeIncidentService()
      ..activeIncidents = [_makeIncident('inc-1'), _makeIncident('inc-2')];
    final provider = IncidentProvider(
      incidentService: service,
      stompService: StompService(),
    );

    await provider.loadActiveIncidents();
    expect(provider.alertQueue.map((e) => e.id).toList(), ['inc-1', 'inc-2']);
    expect(provider.clearedCount, 0);

    await provider.clearAlerts(['inc-1', 'inc-2']);
    expect(provider.alertQueue, isEmpty);
    expect(provider.clearedCount, 2);
    expect(provider.isAlertCleared('inc-1'), isTrue);

    // Reloading active incidents or receiving duplicate STOMP event must keep cleared alerts hidden
    await provider.loadActiveIncidents();
    provider.receiveIncidentForTest(_makeIncident('inc-1'));
    expect(provider.alertQueue, isEmpty);

    // Restoring brings all active alerts back
    await provider.restoreClearedAlerts();
    expect(provider.clearedCount, 0);
    expect(provider.alertQueue.map((e) => e.id).toList(), ['inc-1', 'inc-2']);
  });
}
