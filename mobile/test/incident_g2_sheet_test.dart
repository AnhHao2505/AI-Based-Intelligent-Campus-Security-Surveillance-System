import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:guard_mobile_app/core/network/api_client.dart';
import 'package:guard_mobile_app/features/incident/models/incident_action_errors.dart';
import 'package:guard_mobile_app/features/incident/models/incident_model.dart';
import 'package:guard_mobile_app/features/incident/providers/incident_provider.dart';
import 'package:guard_mobile_app/features/incident/services/incident_service.dart';
import 'package:guard_mobile_app/features/incident/services/stomp_service.dart';
import 'package:guard_mobile_app/features/incident/widgets/incident_detail_sheet.dart';
import 'package:material_ui/material_ui.dart';
import 'package:provider/provider.dart';
import 'package:shared_preferences/shared_preferences.dart';

IncidentModel _g2Incident(
  String eventType, [
  Map<String, dynamic> fields = const {},
]) => IncidentModel.fromJson({
  'id': 'incident-1',
  'eventType': eventType,
  'claimedById': 'guard-me',
  'status': 'CLAIMED',
  'requiresOnSite': true,
  ...fields,
});

class _RecordingIncidentService extends IncidentService {
  _RecordingIncidentService(this.eventType) : super(ApiClient());

  final String eventType;
  Map<String, String?>? resolution;
  String? releasedId;
  List<IncidentModel> active = [];
  Completer<List<IncidentModel>>? firstRead;

  @override
  Future<List<IncidentModel>> getActiveIncidents({String? building}) {
    final pending = firstRead;
    firstRead = null;
    return pending?.future ?? Future.value(active);
  }

  @override
  Future<List<IncidentModel>> getIncidents({
    String? building,
    String? status,
  }) async => [];

  @override
  Future<IncidentModel> releaseIncident(String incidentId) async {
    releasedId = incidentId;
    return _g2Incident(eventType, {'status': 'NEW', 'claimedById': null});
  }

  @override
  Future<IncidentModel> resolveIncident(
    String incidentId, {
    required String outcome,
    required String resolutionCategory,
    String? resolutionNotes,
    String? evidenceImageUrl,
    String? falseAlarmReason,
  }) async {
    resolution = {
      'incidentId': incidentId,
      'outcome': outcome,
      'resolutionCategory': resolutionCategory,
      'resolutionNotes': resolutionNotes,
      'falseAlarmReason': falseAlarmReason,
    };
    return _g2Incident(eventType, {'status': 'RESOLVED_DISMISSED'});
  }
}

void main() {
  for (final eventType in ['SUSPICIOUS_MOVING_OBJECT', 'ANIMAL_INTRUSION']) {
    group(eventType, () => _testG2Sheet(eventType));
  }
}

void _testG2Sheet(String eventType) {
  IncidentModel g2Incident([Map<String, dynamic> fields = const {}]) =>
      _g2Incident(eventType, fields);

  late IncidentProvider provider;
  late _RecordingIncidentService service;

  setUp(() {
    SharedPreferences.setMockInitialValues({});
    service = _RecordingIncidentService(eventType);
    provider = IncidentProvider(
      incidentService: service,
      stompService: StompService(),
    );
  });

  tearDown(() => provider.dispose());

  Future<void> openSheet(
    WidgetTester tester,
    IncidentModel incident, {
    String guard = 'guard-me',
  }) async {
    tester.view.physicalSize = const Size(1000, 1300);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    service.active = [incident];
    await tester.pumpWidget(
      ChangeNotifierProvider.value(
        value: provider,
        child: MaterialApp(
          home: Scaffold(
            body: IncidentDetailSheet(
              key: ValueKey(incident),
              incident: incident,
              guardId: guard,
              onResolved: () {},
            ),
          ),
        ),
      ),
    );
    await tester.pumpAndSettle();
  }

  testWidgets('holder has camera action and cannot resolve before arrival', (
    tester,
  ) async {
    await openSheet(tester, g2Incident());
    expect(find.text('Cần đến tận nơi'), findsOneWidget);
    expect(find.text('Tôi đã đến nơi'), findsOneWidget);
    expect(find.text('Trả lại sự cố'), findsOneWidget);
    expect(find.text(arrivalRequiredMessage), findsOneWidget);
    for (final text in ['Xác nhận', 'Bác bỏ']) {
      final button = tester.widget<ChoiceChip>(
        find.widgetWithText(ChoiceChip, text),
      );
      expect(button.onSelected, isNull);
    }
    expect(
      tester
          .widget<ElevatedButton>(
            find.widgetWithText(ElevatedButton, 'Xử lý xong'),
          )
          .onPressed,
      isNull,
    );
  });

  testWidgets('arrival unlocks the two outcomes and hides camera action', (
    tester,
  ) async {
    await openSheet(
      tester,
      g2Incident({
        'onSiteAt': '2026-12-12T22:30:00+07:00',
        'onSiteMethod': 'CAMERA',
      }),
    );
    expect(find.text('Tôi đã đến nơi'), findsNothing);
    expect(find.text(arrivalRequiredMessage), findsNothing);
    for (final text in ['Xác nhận', 'Bác bỏ']) {
      expect(
        tester
            .widget<ChoiceChip>(find.widgetWithText(ChoiceChip, text))
            .onSelected,
        isNotNull,
      );
    }
  });

  testWidgets('a colleague sees evidence but no holder actions', (
    tester,
  ) async {
    await openSheet(tester, g2Incident(), guard: 'colleague');
    expect(find.text('Cần đến tận nơi'), findsOneWidget);
    expect(find.text('Tôi đã đến nơi'), findsNothing);
    expect(find.text('Trả lại sự cố'), findsNothing);
    expect(find.text('Xác nhận'), findsNothing);
    expect(find.text('Bác bỏ'), findsNothing);
  });

  testWidgets(
    'dismissing a G2 incident requires a reason and submits it with notes',
    (tester) async {
      await openSheet(tester, g2Incident({'requiresOnSite': false}));
      await tester.tap(find.text('Bác bỏ'));
      await tester.pumpAndSettle();
      expect(find.text('Bạn có chắc đây là báo động giả?'), findsOneWidget);
      expect(
        tester
            .widget<FilledButton>(find.widgetWithText(FilledButton, 'Bỏ qua'))
            .onPressed,
        isNull,
      );
      expect(service.resolution, isNull);

      final dialog = find.byType(AlertDialog);
      await tester.tap(
        find.descendant(
          of: dialog,
          matching: find.byType(DropdownButtonFormField<String>),
        ),
      );
      await tester.pumpAndSettle();
      expect(
        find.text('Con vật'),
        eventType == 'ANIMAL_INTRUSION' ? findsNothing : findsWidgets,
      );
      expect(find.text('Ánh sáng'), findsWidgets);
      expect(find.text('Khác'), findsWidgets);
      await tester.tap(find.text('Rèm–vật treo').last);
      await tester.pumpAndSettle();
      await tester.enterText(
        find.descendant(of: dialog, matching: find.byType(TextField)),
        'Rèm ở cửa',
      );
      await tester.tap(find.text('Bỏ qua'));
      await tester.pumpAndSettle();

      expect(service.resolution, {
        'incidentId': 'incident-1',
        'outcome': 'DISMISSED',
        'resolutionCategory': 'FALSE_ALARM',
        'resolutionNotes': 'Rèm ở cửa',
        'falseAlarmReason': 'HANGING_OBJECT',
      });
    },
  );

  testWidgets(
    'release waits for confirmation and then returns the incident to the queue',
    (tester) async {
      await openSheet(tester, g2Incident());
      await tester.tap(find.text('Trả lại sự cố'));
      await tester.pumpAndSettle();
      expect(service.releasedId, isNull);
      await tester.tap(find.text('Huỷ'));
      await tester.pumpAndSettle();
      expect(service.releasedId, isNull);

      await tester.tap(find.text('Trả lại sự cố'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Trả lại'));
      await tester.pumpAndSettle();
      expect(service.releasedId, 'incident-1');
      expect(provider.alertQueue.single.isNew, isTrue);
      expect(provider.alertQueue.single.eventType, eventType);
      expect(find.text('Trả lại sự cố'), findsNothing);
      expect(find.text('Tôi đã đến nơi'), findsNothing);
    },
  );

  testWidgets(
    'camera arrival unlocks an open sheet while an older REST snapshot is pending',
    (tester) async {
      final pending = Completer<List<IncidentModel>>();
      service.firstRead = pending;
      final incident = g2Incident();
      await openSheet(tester, incident);
      const arrivedAt = '2026-12-12T22:30:00+07:00';
      service.active = [
        g2Incident({
          'onSiteAt': arrivedAt,
          'onSiteMethod': 'CAMERA',
          'onSiteByName': 'Bảo vệ An',
        }),
      ];
      provider.receiveUpdateForTest({
        'incidentId': incident.id,
        'status': 'CLAIMED',
        'requiresOnSite': true,
        'onSiteAt': arrivedAt,
        'onSiteMethod': 'CAMERA',
        'onSiteById': 'guard-me',
        'onSiteByName': 'Bảo vệ An',
      });
      await tester.pumpAndSettle();
      expect(find.text(arrivalRequiredMessage), findsNothing);
      expect(find.text('Người xác nhận · Bảo vệ An'), findsOneWidget);

      pending.complete([incident]);
      await tester.pumpAndSettle();
      expect(find.text(arrivalRequiredMessage), findsNothing);
      expect(
        tester
            .widget<ChoiceChip>(find.widgetWithText(ChoiceChip, 'Xác nhận'))
            .onSelected,
        isNotNull,
      );
    },
  );

  testWidgets(
    'strangerAttached reloads the related event DTO in the open sheet',
    (tester) async {
      final incident = g2Incident();
      await openSheet(tester, incident);
      expect(find.text('Sự kiện liên quan'), findsNothing);
      const cameraId = 'ab9cc0d7-244c-4040-8f26-865488524604';
      service.active = [
        g2Incident({
          'relatedEvents': [
            {
              'id': 'e26e98c1-280b-4dd9-baf3-07667b81a105',
              'eventId': 'edge-1',
              'eventType': 'UNKNOWN_PERSON',
              'cameraId': cameraId,
              'occurredAt': '2026-12-12T22:31:00+07:00',
              'snapshotKey': null,
            },
          ],
        }),
      ];
      provider.receiveUpdateForTest({
        'incidentId': incident.id,
        'strangerAttached': true,
        'strangerEventId': 'edge-1',
        'strangerCameraCode': 'CAM-01',
      });
      await tester.pumpAndSettle();
      expect(find.text('Sự kiện liên quan'), findsOneWidget);
      expect(find.text('Camera · $cameraId'), findsOneWidget);
    },
  );

  testWidgets('resolved and non-G2 incidents have no G2 actions', (
    tester,
  ) async {
    await openSheet(tester, g2Incident({'status': 'RESOLVED_DISMISSED'}));
    expect(find.text('Tôi đã đến nơi'), findsNothing);
    expect(find.text('Trả lại sự cố'), findsNothing);
    expect(find.text('Bác bỏ'), findsNothing);

    await openSheet(tester, g2Incident({'eventType': 'UNKNOWN_PERSON'}));
    expect(find.text('Cần đến tận nơi'), findsNothing);
    expect(find.text('Tôi đã đến nơi'), findsNothing);
    expect(find.text('Trả lại sự cố'), findsNothing);
    expect(find.text('Báo cáo xử lý'), findsOneWidget);
  });
}
