import 'package:flutter_test/flutter_test.dart';
import 'package:guard_mobile_app/features/incident/models/incident_resolution_rules.dart';

void main() {
  const verified = IncidentResolutionRules.outcomeVerified;
  const dismissed = IncidentResolutionRules.outcomeDismissed;
  const falseAlarm = IncidentResolutionRules.categoryFalseAlarm;
  final allCategories = IncidentResolutionRules.categoryLabels.keys.toList();

  group(
    'isCategoryAllowed (khớp backend: VERIFIED không đi với FALSE_ALARM)',
    () {
      test('VERIFIED + FALSE_ALARM không hợp lệ', () {
        expect(
          IncidentResolutionRules.isCategoryAllowed(verified, falseAlarm),
          isFalse,
        );
      });

      test('VERIFIED đi được với mọi biện pháp còn lại', () {
        for (final category in allCategories.where((c) => c != falseAlarm)) {
          expect(
            IncidentResolutionRules.isCategoryAllowed(verified, category),
            isTrue,
            reason: category,
          );
        }
      });

      test('DISMISSED đi được với mọi biện pháp (không tự thêm quy tắc)', () {
        for (final category in allCategories) {
          expect(
            IncidentResolutionRules.isCategoryAllowed(dismissed, category),
            isTrue,
            reason: category,
          );
        }
      });
    },
  );

  group('allowedCategories (lọc dropdown)', () {
    test('VERIFIED: bỏ FALSE_ALARM, giữ thứ tự hiển thị', () {
      expect(
        IncidentResolutionRules.allowedCategories(verified),
        equals([
          'REMINDED_DISPERSED',
          'ESCORTED_OUT',
          'REPORT_FILED',
          'DETAINED_ESCALATED',
          'OTHER',
        ]),
      );
    });

    test('DISMISSED: đủ 6 biện pháp', () {
      expect(
        IncidentResolutionRules.allowedCategories(dismissed),
        equals(allCategories),
      );
      expect(allCategories, hasLength(6));
    });
  });

  group('categoryAfterOutcomeChange (đặt lại khi đổi kết quả)', () {
    test('Đổi sang VERIFIED khi đang FALSE_ALARM -> trống', () {
      expect(
        IncidentResolutionRules.categoryAfterOutcomeChange(
          verified,
          falseAlarm,
        ),
        isNull,
      );
    });

    test('Đổi sang VERIFIED khi biện pháp còn hợp lệ -> giữ nguyên', () {
      expect(
        IncidentResolutionRules.categoryAfterOutcomeChange(
          verified,
          'ESCORTED_OUT',
        ),
        equals('ESCORTED_OUT'),
      );
    });

    test('Đổi sang DISMISSED -> giữ nguyên mọi biện pháp', () {
      for (final category in allCategories) {
        expect(
          IncidentResolutionRules.categoryAfterOutcomeChange(
            dismissed,
            category,
          ),
          equals(category),
        );
      }
    });

    test('Đang trống -> vẫn trống', () {
      expect(
        IncidentResolutionRules.categoryAfterOutcomeChange(verified, null),
        isNull,
      );
      expect(
        IncidentResolutionRules.categoryAfterOutcomeChange(dismissed, null),
        isNull,
      );
    });
  });
}
