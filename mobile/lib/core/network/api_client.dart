import 'package:dio/dio.dart';
import 'package:flutter/foundation.dart';
import '../constants/api_endpoints.dart';
import '../utils/storage_helper.dart';

class ApiClient {
  late final Dio dio;

  /// Thông báo khi phiên không còn hiệu lực (dùng cho cả lỗi 401 hiển thị và màn đăng nhập).
  static const String sessionExpiredMessage = 'Phiên đăng nhập đã hết hạn. Vui lòng đăng nhập lại.';

  /// Endpoint xác thực trả 401 vì sai thông tin đăng nhập / link, không phải vì phiên hết hạn.
  static const List<String> _sessionlessAuthPaths = [
    '/api/auth/login',
    '/api/auth/google',
    '/api/auth/send-reset-link',
    '/api/auth/reset-password',
    '/api/auth/password-policy',
  ];

  /// Gọi khi máy chủ từ chối token đang lưu (401). Gắn sau khi tạo (main.dart nối vào đăng xuất của AuthProvider).
  Future<void> Function()? onUnauthorized;

  /// Khoảng tối thiểu giữa hai lần [probeSession] (STOMP nối lại mỗi 4 s, không gọi /me theo nhịp đó).
  static const Duration sessionProbeMinInterval = Duration(seconds: 30);

  final Future<String?> Function() _tokenReader;
  bool _unauthorizedInFlight = false;
  DateTime? _lastSessionProbeAt;

  ApiClient({Future<String?> Function()? tokenReader})
      : _tokenReader = tokenReader ?? StorageHelper.getToken {
    dio = Dio(
      BaseOptions(
        baseUrl: ApiEndpoints.baseUrl,
        connectTimeout: const Duration(seconds: 10),
        receiveTimeout: const Duration(seconds: 10),
        headers: {
          'Content-Type': 'application/json',
          'Accept': 'application/json',
        },
      ),
    );

    dio.interceptors.add(
      InterceptorsWrapper(
        onRequest: (options, handler) async {
          // Always ensure the latest baseUrl is used
          options.baseUrl = ApiEndpoints.baseUrl;

          // Inject Bearer token if available
          final token = await _tokenReader();
          if (token != null && token.isNotEmpty) {
            options.headers['Authorization'] = 'Bearer $token';
          }
          return handler.next(options);
        },
        onResponse: (response, handler) {
          response.data = unwrapApiResponseData(response.data);
          return handler.next(response);
        },
        onError: (DioException error, handler) async {
          await _notifyIfSessionRejected(error);
          return handler.next(error);
        },
      ),
    );
  }

  /// 401 cho đúng token đang lưu (không phải endpoint đăng nhập) → gọi [onUnauthorized] một lần.
  /// Mất mạng, timeout, 403, 5xx không đi qua đây. Không chờ đăng xuất xong để request lỗi trả về ngay.
  Future<void> _notifyIfSessionRejected(DioException error) async {
    if (error.response?.statusCode != 401) return;
    final handler = onUnauthorized;
    if (handler == null || _unauthorizedInFlight) return;

    final request = error.requestOptions;
    if (_isSessionlessAuthPath(request.uri.path)) return;
    final sentAuth = request.headers['Authorization'];
    if (sentAuth is! String || !sentAuth.startsWith('Bearer ')) return;

    String? storedToken;
    try {
      storedToken = await _tokenReader();
    } catch (_) {
      return;
    }
    // Token đã đổi (đăng nhập lại) hoặc đã xoá (đã đăng xuất) thì 401 này là của phiên cũ
    if (storedToken == null || storedToken.isEmpty || sentAuth != 'Bearer $storedToken') return;
    if (_unauthorizedInFlight) return;

    _unauthorizedInFlight = true;
    debugPrint('[AUTH] Server rejected the current token (401 ${request.method} ${request.uri.path}), signing out');
    Future<void>.sync(handler).catchError((Object e) {
      debugPrint('[AUTH] Sign-out after 401 failed: $e');
    }).whenComplete(() => _unauthorizedInFlight = false);
  }

  /// Hỏi REST xem token đang lưu còn hiệu lực không (GET /api/auth/me). Dùng khi STOMP bị máy chủ từ chối
  /// mà không có request REST nào đang chạy: nếu /me trả 401 thì interceptor gọi [onUnauthorized] như mọi request.
  /// Gọi dày hơn [minInterval] thì bỏ qua; lỗi mạng / 5xx bỏ qua, không đổi phiên.
  Future<void> probeSession({Duration minInterval = sessionProbeMinInterval}) async {
    final now = DateTime.now();
    final last = _lastSessionProbeAt;
    if (last != null && now.difference(last) < minInterval) return;
    _lastSessionProbeAt = now;
    try {
      await dio.get(ApiEndpoints.me);
    } catch (_) {
      // Kết quả 401 đã được interceptor xử lý; lỗi khác giữ nguyên phiên
    }
  }

  static bool _isSessionlessAuthPath(String path) =>
      _sessionlessAuthPaths.any(path.endsWith);

  /// Unwrap the backend ApiResponse envelope while keeping compatibility with
  /// endpoints that still return a raw payload.
  static dynamic unwrapApiResponseData(dynamic body) {
    if (body is Map && body.containsKey('httpCode') && body.containsKey('message')) {
      return body['data'];
    }
    return body;
  }

  // Helper method to format human-readable error messages
  static String formatError(dynamic error) {
    if (error is DioException) {
      if (error.response != null) {
        final data = error.response?.data;
        if (data is Map) {
          if (data.containsKey('message') && data['message'] != null && data['message'].toString().isNotEmpty) {
            return data['message'].toString();
          }
          if (data.containsKey('detail') && data['detail'] != null && data['detail'].toString().isNotEmpty) {
            return data['detail'].toString();
          }
          if (data.containsKey('error') && data['error'] != null && data['error'].toString().isNotEmpty) {
            return data['error'].toString();
          }
          if (data.containsKey('errors') && data['errors'] != null) {
            final errs = data['errors'];
            if (errs is Map) {
              return errs.values.join(', ');
            }
            if (errs is List && errs.isNotEmpty) {
              return errs.map((e) => e is Map ? (e['defaultMessage'] ?? e['message'] ?? e.toString()) : e.toString()).join(', ');
            }
          }
        }
        if (data is String && data.isNotEmpty) {
          return data;
        }
        if (error.response?.statusCode == 401) {
          return sessionExpiredMessage;
        }
        if (error.response?.statusCode == 403) {
          return 'Bạn không có quyền thực hiện thao tác này.';
        }
        if (error.response?.statusCode == 409) {
          return 'Thao tác bị xung đột hoặc đã được xử lý.';
        }
        return 'Lỗi máy chủ (${error.response?.statusCode})';
      }
      if (error.type == DioExceptionType.connectionTimeout ||
          error.type == DioExceptionType.receiveTimeout) {
        return 'Kết nối tới máy chủ quá hạn. Vui lòng kiểm tra lại mạng.';
      }
      if (error.type == DioExceptionType.connectionError) {
        return 'Không thể kết nối tới máy chủ (${ApiEndpoints.baseUrl}). Vui lòng kiểm tra địa chỉ IP / Wi-Fi.';
      }
    }
    return error.toString();
  }
}
