import 'package:material_ui/material_ui.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:guard_mobile_app/core/network/api_client.dart';
import 'package:guard_mobile_app/features/shift/models/guard_shift_model.dart';
import 'package:guard_mobile_app/features/shift/providers/shift_provider.dart';
import 'package:guard_mobile_app/features/shift/widgets/active_shift_card.dart';
import 'package:intl/date_symbol_data_local.dart';
import 'package:provider/provider.dart';

void main() {
  setUpAll(() async {
    await initializeDateFormatting('vi', null);
  });

  Future<void> pumpCard(WidgetTester tester, Map<String, dynamic> extra) async {
    final shift = GuardShiftModel.fromJson({
      'id': 'shift-1',
      'shiftDate': '2026-10-31',
      'shiftType': 'SHIFT_MORNING',
      'startTime': '06:00',
      'endTime': '14:00',
      'status': 'SCHEDULED',
      ...extra,
    });
    await tester.pumpWidget(
      ChangeNotifierProvider(
        create: (_) => ShiftProvider(ApiClient()),
        child: MaterialApp(
          home: Scaffold(
            body: SingleChildScrollView(
              child: ActiveShiftCard(
                shift: shift,
                selectedDate: DateTime(2026, 10, 31),
              ),
            ),
          ),
        ),
      ),
    );
  }

  testWidgets(
    'V155: thẻ ca không còn dòng "Khu vực" / "Vị trí trực" (kể cả khi backend cũ còn gửi), vẫn hiện "Địa điểm"',
    (tester) async {
      await pumpCard(tester, {
        'areaName': 'Sảnh A',
        'building': 'Tòa Alpha',
        'dutyPostLabel': 'Cổng chính',
      });

      expect(find.textContaining('Khu vực'), findsNothing);
      expect(find.textContaining('Vị trí trực'), findsNothing);
      expect(find.textContaining('Sảnh A'), findsNothing);
      expect(find.text('Địa điểm: Tòa Alpha'), findsOneWidget);
    },
  );

  testWidgets(
    'Ca luân chuyển: hiện "Luân chuyển: {buildingName}"; dòng Địa điểm giữ nguyên theo field building',
    (tester) async {
      await pumpCard(tester, {
        'building': 'Tòa Alpha',
        'buildingName': 'Tòa Beta',
        'crossBuilding': true,
      });

      expect(find.text('Luân chuyển: Tòa Beta'), findsOneWidget);
      expect(find.text('Địa điểm: Tòa Alpha'), findsOneWidget);
    },
  );

  testWidgets(
    'Ca không luân chuyển (hoặc backend chưa có crossBuilding): không hiện nhãn "Luân chuyển"',
    (tester) async {
      await pumpCard(tester, {
        'building': 'Tòa Alpha',
        'buildingName': 'Tòa Alpha',
        'crossBuilding': false,
      });
      expect(find.textContaining('Luân chuyển'), findsNothing);

      await pumpCard(tester, {'building': 'Tòa Alpha'});
      expect(find.textContaining('Luân chuyển'), findsNothing);
    },
  );

  testWidgets('Ca chỉ có toà: hiện "Địa điểm", không có dòng khu vực / vị trí trực', (tester) async {
    await pumpCard(tester, {'building': 'Tòa Alpha'});
    expect(find.text('Địa điểm: Tòa Alpha'), findsOneWidget);
    expect(find.textContaining('Khu vực'), findsNothing);
    expect(find.textContaining('Vị trí trực'), findsNothing);
  });
}
