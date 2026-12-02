import 'package:flutter_test/flutter_test.dart';
import 'package:guard_mobile_app/features/incident/models/incident_resolution_rules.dart';

void main() {
  const verified = IncidentResolutionRules.outcomeVerified;
  const dismissed = IncidentResolutionRules.outcomeDismissed;
  const falseAlarm = IncidentResolutionRules.categoryFalseAlarm;
  const authorizedException = 'AUTHORIZED_EXCEPTION';
  final allMobileCategories =
      IncidentResolutionRules.categoryLabels.keys.toList();

  const verifiedAllowed = [
    'REMINDED_DISPERSED',
    'ESCORTED_OUT',
    'REPORT_FILED',
    'DETAINED_ESCALATED',
    'OTHER',
  ];
  const verifiedForbidden = [falseAlarm, authorizedException];

  const dismissedAllowed = [
    'ESCORTED_OUT',
    falseAlarm,
    'OTHER',
  ];
  const dismissedAllowedWithBackendOnly = [
    ...dismissedAllowed,
    authorizedException,
  ];
  const dismissedForbidden = [
    'REMINDED_DISPERSED',
    'REPORT_FILED',
    'DETAINED_ESCALATED',
  ];

  group('isCategoryAllowed (khớp quy tắc backend)', () {
    test('VERIFIED từ chối FALSE_ALARM và AUTHORIZED_EXCEPTION', () {
      for (final category in verifiedForbidden) {
        expect(
          IncidentResolutionRules.isCategoryAllowed(verified, category),
          isFalse,
          reason: 'VERIFIED + $category',
        );
      }
    });

    test('VERIFIED cho phép 5 biện pháp vi phạm thật', () {
      for (final category in verifiedAllowed) {
        expect(
          IncidentResolutionRules.isCategoryAllowed(verified, category),
          isTrue,
          reason: 'VERIFIED + $category',
        );
      }
    });

    test('DISMISSED từ chối REMINDED_DISPERSED, REPORT_FILED, DETAINED_ESCALATED', () {
      for (final category in dismissedForbidden) {
        expect(
          IncidentResolutionRules.isCategoryAllowed(dismissed, category),
          isFalse,
          reason: 'DISMISSED + $category',
        );
      }
    });

    test('DISMISSED cho phép FALSE_ALARM, AUTHORIZED_EXCEPTION, ESCORTED_OUT, OTHER', () {
      for (final category in dismissedAllowedWithBackendOnly) {
        expect(
          IncidentResolutionRules.isCategoryAllowed(dismissed, category),
          isTrue,
          reason: 'DISMISSED + $category',
        );
      }
    });
  });

  group('allowedCategories (lọc dropdown mobile 6 mục)', () {
    test('VERIFIED: 5 biện pháp, giữ thứ tự hiển thị', () {
      expect(
        IncidentResolutionRules.allowedCategories(verified),
        equals(verifiedAllowed),
      );
    });

    test('DISMISSED: 3 biện pháp hợp lệ trên mobile, giữ thứ tự hiển thị', () {
      expect(allMobileCategories, hasLength(6));
      expect(
        IncidentResolutionRules.allowedCategories(dismissed),
        equals(dismissedAllowed),
      );
    });
  });

  group('categoryAfterOutcomeChange (đặt lại khi đổi kết quả)', () {
    test('Đổi sang VERIFIED khi biện pháp không hợp lệ -> trống', () {
      for (final category in verifiedForbidden) {
        expect(
          IncidentResolutionRules.categoryAfterOutcomeChange(
            verified,
            category,
          ),
          isNull,
          reason: category,
        );
      }
    });

    test('Đổi sang VERIFIED khi biện pháp còn hợp lệ -> giữ nguyên', () {
      for (final category in verifiedAllowed) {
        expect(
          IncidentResolutionRules.categoryAfterOutcomeChange(
            verified,
            category,
          ),
          equals(category),
          reason: category,
        );
      }
    });

    test('Đổi sang DISMISSED khi biện pháp không hợp lệ -> trống', () {
      for (final category in dismissedForbidden) {
        expect(
          IncidentResolutionRules.categoryAfterOutcomeChange(
            dismissed,
            category,
          ),
          isNull,
          reason: category,
        );
      }
    });

    test('Đổi sang DISMISSED khi biện pháp còn hợp lệ -> giữ nguyên', () {
      for (final category in dismissedAllowedWithBackendOnly) {
        expect(
          IncidentResolutionRules.categoryAfterOutcomeChange(
            dismissed,
            category,
          ),
          equals(category),
          reason: category,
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
