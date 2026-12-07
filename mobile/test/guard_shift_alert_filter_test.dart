import 'package:dio/dio.dart';
import 'package:material_ui/material_ui.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:guard_mobile_app/core/constants/api_endpoints.dart';
import 'package:guard_mobile_app/core/network/api_client.dart';
import 'package:guard_mobile_app/features/incident/models/incident_model.dart';
import 'package:guard_mobile_app/features/incident/providers/incident_provider.dart';
import 'package:guard_mobile_app/features/incident/screens/incident_list_screen.dart';
import 'package:guard_mobile_app/features/incident/services/incident_service.dart';
import 'package:guard_mobile_app/features/incident/services/stomp_service.dart';
import 'package:guard_mobile_app/features/incident/widgets/incident_alert_banner.dart';
import 'package:guard_mobile_app/features/shift/providers/shift_provider.dart';
import 'package:intl/intl.dart';
import 'package:provider/provider.dart';
import 'package:shared_preferences/shared_preferences.dart';

class _ShiftStubIncidentService extends IncidentService {
  List<IncidentModel> activeToReturn = [];

  _ShiftStubIncidentService() : super(ApiClient());

  @override
  Future<List<IncidentModel>> getActiveIncidents({String? building}) async {
    return activeToReturn;
  }

  @override
  Future<List<IncidentModel>> getIncidents({
    String? building,
    String? status,
  }) async {
    return activeToReturn;
  }
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  setUp(() {
    SharedPreferences.setMockInitialValues({});
  });

  group('Guard mobile unfiltered alerts & shift-gated claim', () {
    test(
      'ApiEndpoints does not filter guard incident endpoints by assignedShiftOnly',
      () {
        expect(ApiEndpoints.incidentsAll, isNot(contains('assignedShiftOnly')));
        expect(
          ApiEndpoints.activeIncidentsAll,
          isNot(contains('assignedShiftOnly')),
        );
        expect(
          ApiEndpoints.incidentsFiltered(building: 'ALPHA', status: 'NEW'),
          allOf(
            contains('building=ALPHA'),
            contains('status=NEW'),
            isNot(contains('assignedShiftOnly')),
          ),
        );
        expect(
          ApiEndpoints.activeIncidents('ALPHA'),
          allOf(
            contains('building=ALPHA'),
            isNot(contains('assignedShiftOnly')),
          ),
        );
      },
    );

    test(
      'loadActiveIncidents prunes off-shift or stale alerts missing from server response',
      () async {
        final service = _ShiftStubIncidentService();
        final provider = IncidentProvider(
          incidentService: service,
          stompService: StompService(),
        );

        final allowed = IncidentModel(
          id: 'inc-in-shift',
          cameraCode: 'CAM-001',
          eventType: 'PERSON_INTRUSION',
          status: 'NEW',
        );
        final notAllowed = IncidentModel(
          id: 'inc-off-shift',
          cameraCode: 'CAM-002',
          eventType: 'UNKNOWN_PERSON',
          status: 'NEW',
        );

        service.activeToReturn = [allowed, notAllowed];
        await provider.loadActiveIncidents();
        expect(
          provider.alertQueue.map((e) => e.id).toList(),
          equals(['inc-in-shift', 'inc-off-shift']),
        );

        service.activeToReturn = [allowed];
        await provider.loadActiveIncidents();
        expect(
          provider.alertQueue.map((e) => e.id).toList(),
          equals(['inc-in-shift']),
        );

        service.activeToReturn = [];
        await provider.loadActiveIncidents();
        expect(provider.alertQueue, isEmpty);
      },
    );

    test(
      'ShiftProvider.hasAcceptedActiveShift is true only for CHECKED_IN active shift',
      () async {
        final now = DateTime.now();
        final today = DateFormat('yyyy-MM-dd').format(now);
        final start = DateFormat(
          'HH:mm:ss',
        ).format(now.subtract(const Duration(hours: 1)));
        final futureEnd = DateFormat(
          'HH:mm:ss',
        ).format(now.add(const Duration(hours: 2)));
        final pastEnd = DateFormat(
          'HH:mm:ss',
        ).format(now.subtract(const Duration(minutes: 5)));

        ApiClient makeClientWithShifts(List<Map<String, dynamic>> shifts) {
          final client = ApiClient();
          client.dio.interceptors.add(
            InterceptorsWrapper(
              onRequest: (options, handler) {
                handler.resolve(
                  Response(
                    requestOptions: options,
                    statusCode: 200,
                    data: shifts,
                  ),
                );
              },
            ),
          );
          return client;
        }

        // 1. No shifts -> false
        final emptyShiftProvider = ShiftProvider(makeClientWithShifts([]));
        await emptyShiftProvider.fetchWeeklyShifts();
        expect(emptyShiftProvider.hasAcceptedActiveShift, isFalse);

        // 2. Assigned (SCHEDULED) but not accepted yet -> false
        final scheduledShiftProvider = ShiftProvider(
          makeClientWithShifts([
            {
              'id': 's1',
              'guardId': 'g1',
              'shiftDate': today,
              'shiftType': 'SHIFT_AFTERNOON',
              'startTime': start,
              'endTime': futureEnd,
              'status': 'SCHEDULED',
            },
          ]),
        );
        await scheduledShiftProvider.fetchWeeklyShifts();
        expect(scheduledShiftProvider.hasAcceptedActiveShift, isFalse);

        // 3. CHECKED_IN in an ended shift -> false
        final endedShiftProvider = ShiftProvider(
          makeClientWithShifts([
            {
              'id': 's2',
              'guardId': 'g1',
              'shiftDate': today,
              'shiftType': 'SHIFT_MORNING',
              'startTime': start,
              'endTime': pastEnd,
              'status': 'CHECKED_IN',
            },
          ]),
        );
        await endedShiftProvider.fetchWeeklyShifts();
        expect(endedShiftProvider.hasAcceptedActiveShift, isFalse);

        // 4. Assigned and CHECKED_IN in active shift -> true
        final activeShiftProvider = ShiftProvider(
          makeClientWithShifts([
            {
              'id': 's3',
              'guardId': 'g1',
              'shiftDate': today,
              'shiftType': 'SHIFT_AFTERNOON',
              'startTime': start,
              'endTime': futureEnd,
              'status': 'CHECKED_IN',
            },
          ]),
        );
        await activeShiftProvider.fetchWeeklyShifts();
        expect(activeShiftProvider.hasAcceptedActiveShift, isTrue);
      },
    );

    testWidgets(
      'IncidentAlertBanner disables claim button when guard has not accepted active shift',
      (tester) async {
        final service = _ShiftStubIncidentService();
        final incidentProvider = IncidentProvider(
          incidentService: service,
          stompService: StompService(),
        );
        service.activeToReturn = [
          IncidentModel(
            id: 'inc-1',
            cameraCode: 'CAM-001',
            eventType: 'UNKNOWN_PERSON',
            status: 'NEW',
          ),
        ];

        final client = ApiClient();
        client.dio.interceptors.add(
          InterceptorsWrapper(
            onRequest: (options, handler) => handler.resolve(
              Response(
                requestOptions: options,
                statusCode: 200,
                data: <dynamic>[],
              ),
            ),
          ),
        );
        final shiftProvider = ShiftProvider(client);

        await tester.runAsync(() async {
          await incidentProvider.loadActiveIncidents();
          await shiftProvider.fetchWeeklyShifts();
        });

        await tester.pumpWidget(
          MultiProvider(
            providers: [
              ChangeNotifierProvider.value(value: incidentProvider),
              ChangeNotifierProvider.value(value: shiftProvider),
            ],
            child: MaterialApp(
              home: Scaffold(
                body: Stack(children: [IncidentAlertBanner(onClaim: (_) {})]),
              ),
            ),
          ),
        );

        expect(find.text('Chưa có ca trực'), findsOneWidget);
        final btn = tester.widget<ButtonStyleButton>(
          find.ancestor(
            of: find.text('Chưa có ca trực'),
            matching: find.byWidgetPredicate((w) => w is ButtonStyleButton),
          ),
        );
        expect(btn.onPressed, isNull);
      },
    );

    testWidgets(
      'IncidentListScreen orders by closest time and formats >24h with exact date and time',
      (tester) async {
        final service = _ShiftStubIncidentService();
        final incidentProvider = IncidentProvider(
          incidentService: service,
          stompService: StompService(),
        );
        final now = DateTime.now();
        final olderCritical = now.subtract(const Duration(hours: 30));
        final newerLow = now.subtract(const Duration(minutes: 15));

        service.activeToReturn = [
          IncidentModel(
            id: 'old-crit',
            cameraCode: 'CAM-OLD',
            areaName: 'Khu Cũ',
            eventType: 'UNAUTHORIZED_PERSON', // higher severity
            status: 'NEW',
            detectedAt: olderCritical,
          ),
          IncidentModel(
            id: 'new-low',
            cameraCode: 'CAM-NEW',
            areaName: 'Khu Mới',
            eventType: 'UNKNOWN_PERSON', // lower severity, closer time
            status: 'NEW',
            detectedAt: newerLow,
          ),
        ];

        await tester.runAsync(() async {
          await incidentProvider.loadActiveIncidents();
        });

        await tester.pumpWidget(
          ChangeNotifierProvider.value(
            value: incidentProvider,
            child: const MaterialApp(home: IncidentListScreen()),
          ),
        );
        await tester.runAsync(() async {
          await Future<void>.delayed(const Duration(milliseconds: 50));
        });
        await tester.pump();
        await tester.pump();

        // Newer alert must appear above older alert despite lower severity
        final newPos = tester.getTopLeft(find.textContaining('Khu Mới')).dy;
        final oldPos = tester.getTopLeft(find.textContaining('Khu Cũ')).dy;
        expect(newPos, lessThan(oldPos));

        // < 24h shows relative minutes, >= 24h shows exact HH:mm dd/MM/yyyy
        expect(find.text('15 phút trước'), findsOneWidget);
        final expectedOldTime = DateFormat(
          'HH:mm dd/MM/yyyy',
        ).format(olderCritical.toLocal());
        expect(find.text(expectedOldTime), findsOneWidget);
      },
    );
  });
}
