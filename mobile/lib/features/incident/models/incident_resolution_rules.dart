/// Kết quả (outcome) và biện pháp xử lý (resolutionCategory) khi đóng sự cố.
///
/// Giá trị khớp enum IncidentOutcome / IncidentResolutionCategory của backend. Quy tắc tổ hợp khớp kiểm tra trong
/// SecurityIncidentService.resolveIncident: "Có sự cố" (VERIFIED) không đi kèm "Báo động giả / Nhầm lẫn"
/// (FALSE_ALARM), backend trả 400. Đây là quy tắc duy nhất; thêm quy tắc mới thì sửa ở đây.
class IncidentResolutionRules {
  IncidentResolutionRules._();

  static const String outcomeVerified = 'VERIFIED';
  static const String outcomeDismissed = 'DISMISSED';
  static const String categoryFalseAlarm = 'FALSE_ALARM';

  /// Biện pháp bảo vệ chọn được trên mobile, theo thứ tự hiển thị.
  static const Map<String, String> categoryLabels = {
    'REMINDED_DISPERSED': 'Nhắc nhở & giải tán',
    'ESCORTED_OUT': 'Áp tải ra khỏi khu vực',
    'REPORT_FILED': 'Lập biên bản vi phạm',
    'DETAINED_ESCALATED': 'Tạm giữ / Báo cấp trên',
    categoryFalseAlarm: 'Báo động giả / Nhầm lẫn',
    'OTHER': 'Khác',
  };

  /// [category] có được đi kèm [outcome] không.
  static bool isCategoryAllowed(String outcome, String category) =>
      !(outcome == outcomeVerified && category == categoryFalseAlarm);

  /// Các biện pháp hợp lệ với [outcome], giữ thứ tự của [categoryLabels].
  static List<String> allowedCategories(String outcome) => categoryLabels.keys
      .where((category) => isCategoryAllowed(outcome, category))
      .toList();

  /// Biện pháp sau khi đổi kết quả sang [outcome]: [current] còn hợp lệ thì giữ, không thì trả null (để trống, bảo vệ
  /// chọn lại).
  static String? categoryAfterOutcomeChange(String outcome, String? current) =>
      current != null && isCategoryAllowed(outcome, current) ? current : null;
}
