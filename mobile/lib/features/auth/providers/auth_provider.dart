import 'package:dio/dio.dart';
import 'package:flutter/foundation.dart';
import '../../../core/constants/api_endpoints.dart';
import '../../../core/network/api_client.dart';
import '../../../core/utils/storage_helper.dart';
import '../models/user_model.dart';
import '../../../core/notifications/local_notification_service.dart';

class AuthProvider with ChangeNotifier {
  final ApiClient _apiClient;

  UserModel? _user;
  bool _isLoading = false;
  String? _errorMessage;
  bool _isInitialized = false;
  String? _sessionNotice;
  Future<void>? _expiring;

  /// Dọn phiên bảo vệ (STOMP, foreground service, sự cố, ca) trước khi xoá token — xem GuardSessionTeardown.
  final Future<void> Function()? beforeClearAuth;

  AuthProvider(this._apiClient, {this.beforeClearAuth});

  UserModel? get user => _user;
  bool get isAuthenticated => _user != null;
  bool get isLoading => _isLoading;
  String? get errorMessage => _errorMessage;
  bool get isInitialized => _isInitialized;

  /// Lấy (và xoá) thông báo cần hiện ở màn đăng nhập sau khi phiên bị máy chủ từ chối.
  String? consumeSessionNotice() {
    final notice = _sessionNotice;
    _sessionNotice = null;
    return notice;
  }

  // Restore session on app launch
  Future<void> restoreSession() async {
    _isLoading = true;
    notifyListeners();

    try {
      final token = await StorageHelper.getToken();
      final savedUser = await StorageHelper.getUser();

      if (token != null && token.isNotEmpty && savedUser != null) {
        _user = savedUser;
        // Optionally ping me endpoint to verify token
        try {
          final res = await _apiClient.dio.get(ApiEndpoints.me);
          if (res.data != null) {
            _user = UserModel.fromJson(res.data);
            await StorageHelper.saveUser(_user!);
          }
        } on DioException catch (e) {
          // 401: máy chủ không nhận token này nữa → đăng xuất. Lỗi khác (mất mạng, 5xx): giữ phiên offline
          if (e.response?.statusCode == 401) {
            await expireSession();
          }
        } catch (_) {
          // Token might be offline or temporary network issue; keep offline session
        }
      }
    } catch (_) {
      _user = null;
    } finally {
      _isLoading = false;
      _isInitialized = true;
      notifyListeners();
    }
  }

  // Login with credentials (with automatic server URL discovery)
  Future<bool> login(String email, String password) async {
    _isLoading = true;
    _errorMessage = null;
    notifyListeners();

    final urlsToTry = <String>{
      ApiEndpoints.baseUrl,
      ...ApiEndpoints.candidateBaseUrls,
    }.toList();

    dynamic lastError;

    for (final candidateUrl in urlsToTry) {
      try {
        debugPrint('>>> [LOGIN] Trying candidate URL: $candidateUrl');
        ApiEndpoints.baseUrl = candidateUrl;
        final tryDio = Dio(
          BaseOptions(
            connectTimeout: const Duration(milliseconds: 2500),
            sendTimeout: const Duration(seconds: 3),
            receiveTimeout: const Duration(seconds: 4),
            headers: {
              'Content-Type': 'application/json',
              'Accept': 'application/json',
            },
          ),
        );

        final response = await tryDio.post(
          '$candidateUrl/api/auth/login',
          data: {
            'email': email.trim(),
            'password': password,
          },
        );

        final rawData = ApiClient.unwrapApiResponseData(response.data);
        if (rawData is! Map) {
          throw StateError('Invalid login response from server');
        }
        final data = Map<String, dynamic>.from(rawData);
        final accessToken = data['accessToken']?.toString() ?? '';
        final userData = data['user'];

        if (accessToken.isEmpty || userData is! Map) {
          throw 'Phản hồi đăng nhập không hợp lệ từ máy chủ';
        }

        debugPrint('>>> [LOGIN] Connected successfully to: $candidateUrl');
        ApiEndpoints.baseUrl = candidateUrl;
        _apiClient.dio.options.baseUrl = candidateUrl;
        await StorageHelper.saveBaseUrl(candidateUrl);
        await StorageHelper.saveToken(accessToken);

        final loggedInUser = UserModel.fromJson(Map<String, dynamic>.from(userData));
        await StorageHelper.saveUser(loggedInUser);

        _user = loggedInUser;
        _errorMessage = null;
        _sessionNotice = null;
        _isLoading = false;
        notifyListeners();
        return true;
      } catch (e) {
        debugPrint('>>> [LOGIN] Failed for $candidateUrl with error: $e');
        lastError = e;
        if (e is DioException && e.response != null) {
          final code = e.response?.statusCode;
          if (code == 400 || code == 401 || code == 403) {
            break;
          }
        }
      }
    }

    _errorMessage = ApiClient.formatError(lastError);
    _isLoading = false;
    notifyListeners();
    return false;
  }

  /// Máy chủ từ chối token đang dùng (401): đăng xuất như bấm nút, kèm thông báo cho màn đăng nhập.
  /// Nhiều nơi gọi cùng lúc (interceptor, restoreSession) thì chỉ đăng xuất một lần.
  Future<void> expireSession() {
    final running = _expiring;
    if (running != null) return running;
    if (_user == null) return Future<void>.value();
    final future = logout(notice: ApiClient.sessionExpiredMessage);
    _expiring = future;
    return future.whenComplete(() => _expiring = null);
  }

  // Logout
  Future<void> logout({String? notice}) async {
    _isLoading = true;
    notifyListeners();

    // DEF-16: ngắt STOMP và xoá dữ liệu phiên trước, token xoá sau cùng. Lỗi dọn phiên không chặn đăng xuất.
    final teardown = beforeClearAuth;
    if (teardown != null) {
      try {
        await teardown();
      } catch (e) {
        debugPrint('[AUTH] Session teardown failed: $e');
      }
    }
    await StorageHelper.clearAuth();
    // Không để lại thông báo sự cố của phiên trước trên thiết bị.
    await LocalNotificationService.instance.cancelAll();
    _user = null;
    _errorMessage = null;
    _sessionNotice = notice;
    _isLoading = false;
    notifyListeners();
  }

  void clearError() {
    _errorMessage = null;
    notifyListeners();
  }
}
