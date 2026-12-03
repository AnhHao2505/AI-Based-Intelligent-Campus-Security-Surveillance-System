/// Kết quả (outcome) và biện pháp xử lý (resolutionCategory) khi đóng sự cố.
///
/// Giá trị khớp enum IncidentOutcome / IncidentResolutionCategory của backend. Quy tắc tổ hợp khớp kiểm tra trong
/// SecurityIncidentService.resolveIncident (không hợp lệ -> backend trả 400):
/// - VERIFIED: không đi kèm FALSE_ALARM, AUTHORIZED_EXCEPTION (báo động giả / có quyền thì không phải vi phạm).
/// - DISMISSED: không đi kèm REMINDED_DISPERSED, REPORT_FILED, DETAINED_ESCALATED (đã phải can thiệp/xử lý vi phạm).
///   Cố ý cho phép DISMISSED + ESCORTED_OUT (người vào nhầm khu), DISMISSED + AUTHORIZED_EXCEPTION (người có quyền, ví dụ
///   được cho vào ngoài đơn) và DISMISSED + OTHER (xử lý khác khi bác bỏ).
class IncidentResolutionRules {
  IncidentResolutionRules._();

  static const String outcomeVerified = 'VERIFIED';
  static const String outcomeDismissed = 'DISMISSED';
  static const String categoryFalseAlarm = 'FALSE_ALARM';
  static const String categoryAuthorizedException = 'AUTHORIZED_EXCEPTION';

  /// Biện pháp bảo vệ chọn được trên mobile, theo thứ tự hiển thị.
  static const Map<String, String> categoryLabels = {
    'REMINDED_DISPERSED': 'Nhắc nhở & giải tán',
    'ESCORTED_OUT': 'Áp tải ra khỏi khu vực',
    'REPORT_FILED': 'Lập biên bản vi phạm',
    'DETAINED_ESCALATED': 'Tạm giữ / Báo cấp trên',
    categoryFalseAlarm: 'Báo động giả / Nhầm lẫn',
    categoryAuthorizedException: 'Trường hợp ngoại lệ hợp lệ',
    'OTHER': 'Khác',
  };

  static const Map<String, Set<String>> _allowedByOutcome = {
    outcomeVerified: {
      'REMINDED_DISPERSED',
      'ESCORTED_OUT',
      'REPORT_FILED',
      'DETAINED_ESCALATED',
      'OTHER',
    },
    outcomeDismissed: {
      categoryFalseAlarm,
      categoryAuthorizedException,
      'ESCORTED_OUT',
      'OTHER',
    },
  };

  /// [category] có được đi kèm [outcome] không.
  static bool isCategoryAllowed(String outcome, String category) =>
      _allowedByOutcome[outcome]?.contains(category) ?? false;

  /// Các biện pháp hợp lệ với [outcome], giữ thứ tự của [categoryLabels].
  static List<String> allowedCategories(String outcome) => categoryLabels.keys
      .where((category) => isCategoryAllowed(outcome, category))
      .toList();

  /// Biện pháp sau khi đổi kết quả sang [outcome]: [current] còn hợp lệ thì giữ, không thì trả null (để trống, bảo vệ
  /// chọn lại).
  static String? categoryAfterOutcomeChange(String outcome, String? current) =>
      current != null && isCategoryAllowed(outcome, current) ? current : null;
}
