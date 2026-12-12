import 'package:dio/dio.dart';

import '../../../core/network/api_client.dart';

const arrivalRequiredMessage =
    'Bạn cần đến nơi và được ghi nhận trước khi kết luận sự cố.';

String? incidentErrorCode(DioException error) {
  final body = error.response?.data;
  return body is Map ? (body['errorCode'] ?? body['code'])?.toString() : null;
}

String onSiteActionError(DioException error) {
  final body = error.response?.data;
  final code = incidentErrorCode(error);
  switch (code) {
    case 'VALIDATION_ERROR':
      final fields = body is Map ? body['data'] : null;
      if (fields is Map) {
        final message = fields['image'] ?? fields['reason'];
        if (message is String && message.trim().isNotEmpty) return message;
      }
      return 'Kiểm tra ảnh JPEG và chọn lý do xác nhận đến nơi.';
    case 'INCIDENT_ONSITE_ALREADY_RECORDED':
      return 'Sự cố đã được ghi nhận bảo vệ đến nơi.';
    case 'INCIDENT_ONSITE_NOT_APPLICABLE':
      return 'Sự cố này không áp dụng xác nhận đến nơi.';
    case 'INCIDENT_ONSITE_STORAGE_ERROR':
      return 'Không lưu được ảnh xác nhận. Vui lòng thử lại.';
  }
  if (error.response?.statusCode == 403) {
    return 'Chỉ bảo vệ đang giữ sự cố mới có thể xác nhận đến nơi.';
  }
  return ApiClient.formatError(error);
}

String incidentResolutionError(DioException error) {
  final code = incidentErrorCode(error);
  if (code == 'INCIDENT_ONSITE_REQUIRED') return arrivalRequiredMessage;
  final body = error.response?.data;
  final fields = body is Map ? body['data'] : null;
  if (code == 'VALIDATION_ERROR' &&
      fields is Map &&
      fields.containsKey('falseAlarmReason')) {
    return 'Chọn lý do báo động giả trước khi bác bỏ sự cố.';
  }
  return ApiClient.formatError(error);
}

String incidentReleaseError(DioException error) {
  switch (error.response?.statusCode) {
    case 403:
      return 'Chỉ bảo vệ đang giữ sự cố mới có thể trả lại.';
    case 409:
      return 'Sự cố đã được xử lý hoặc trạng thái đã thay đổi.';
    default:
      return ApiClient.formatError(error);
  }
}
