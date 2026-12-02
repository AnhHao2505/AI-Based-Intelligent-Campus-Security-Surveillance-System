import 'dart:async';
import 'dart:convert';
import 'dart:typed_data';

import 'package:dio/dio.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:guard_mobile_app/core/network/api_client.dart';
import 'package:guard_mobile_app/core/utils/storage_helper.dart';
import 'package:guard_mobile_app/core/theme/theme_provider.dart';
import 'package:guard_mobile_app/features/auth/providers/auth_provider.dart';
import 'package:guard_mobile_app/features/auth/screens/login_screen.dart';
import 'package:guard_mobile_app/features/incident/services/stomp_service.dart';
import 'package:material_ui/material_ui.dart';
import 'package:provider/provider.dart';
import 'package:shared_preferences/shared_preferences.dart';
import 'package:stomp_dart_client/stomp.dart';
import 'package:stomp_dart_client/stomp_config.dart';
import 'package:stomp_dart_client/stomp_frame.dart';

/// Máy chủ từ chối token đang dùng (401) → app tự đăng xuất một lần, về màn đăng nhập.

const _me = {'id': 'guard-me', 'fullName': 'Bảo vệ An', 'email': 'guard.an@fpt.edu.vn', 'role': 'GUARD'};
const _token = 'test-only-jwt';
const _baseUrl = 'http://test.local';

/// Adapter giả: không mở socket, trả kết quả theo [respond] và ghi lại request.
class _FakeAdapter implements HttpClientAdapter {
  _FakeAdapter(this.respond);

  final Future<ResponseBody> Function(RequestOptions options) respond;
  final List<RequestOptions> requests = [];

  @override
  Future<ResponseBody> fetch(
    RequestOptions options,
    Stream<Uint8List>? requestStream,
    Future<void>? cancelFuture,
  ) {
    requests.add(options);
    return respond(options);
  }

  @override
  void close({bool force = false}) {}
}

ResponseBody _status(int code, [Object? body]) => ResponseBody.fromString(
      jsonEncode(body ?? {'httpCode': code, 'message': 'status $code'}),
      code,
      headers: {
        Headers.contentTypeHeader: [Headers.jsonContentType],
      },
    );

Future<ResponseBody> _offline(RequestOptions options) async =>
    throw DioException.connectionError(requestOptions: options, reason: 'offline');

/// ApiClient có token đang lưu đọc từ [stored] (đổi được trong test) và đếm số lần gọi hook.
class _Harness {
  _Harness(Future<ResponseBody> Function(RequestOptions) respond, {Future<void> Function()? hook}) {
    adapter = _FakeAdapter(respond);
    api = ApiClient(tokenReader: () async => stored);
    api.dio.httpClientAdapter = adapter;
    api.onUnauthorized = () async {
      hookCalls++;
      if (hook != null) await hook();
    };
  }

  late final _FakeAdapter adapter;
  late final ApiClient api;
  String? stored = _token;
  int hookCalls = 0;

  Future<void> get(String path) async {
    try {
      await api.dio.get('$_baseUrl$path');
    } on DioException {
      // Request lỗi vẫn ném lỗi như cũ cho nơi gọi
    }
  }
}

Future<void> settle() => Future<void>.delayed(const Duration(milliseconds: 20));

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  setUp(() {
    SharedPreferences.setMockInitialValues({'guard_user_data': jsonEncode(_me)});
    FlutterSecureStorage.setMockInitialValues({'guard_auth_token': _token});
  });

  group('ApiClient: 401 → onUnauthorized', () {
    test('401 với token đang lưu → hook chạy đúng một lần, request vẫn báo lỗi cho nơi gọi', () async {
      final h = _Harness((_) async => _status(401));

      await expectLater(h.api.dio.get('$_baseUrl/api/guard-shifts/my-shifts'), throwsA(isA<DioException>()));
      await settle();

      expect(h.hookCalls, 1);
      expect(h.adapter.requests.single.headers['Authorization'], 'Bearer $_token');
    });

    test('401 ở endpoint đăng nhập / quên mật khẩu → không đăng xuất', () async {
      final h = _Harness((_) async => _status(401));

      for (final path in [
        '/api/auth/login',
        '/api/auth/google',
        '/api/auth/send-reset-link',
        '/api/auth/reset-password',
      ]) {
        await h.get(path);
      }
      await settle();

      expect(h.adapter.requests, hasLength(4));
      expect(h.hookCalls, 0);
    });

    test('401 cho token khác token đang lưu (đã đăng nhập lại / đã đăng xuất) → không đăng xuất', () async {
      // Request gửi token cũ, tới lúc nhận 401 thì máy đã lưu token mới
      late _Harness h;
      h = _Harness((_) async {
        h.stored = 'newer-token';
        return _status(401);
      });
      await h.get('/api/incidents');

      // Token đã bị xoá (đã đăng xuất) trước khi 401 về
      late _Harness cleared;
      cleared = _Harness((_) async {
        cleared.stored = null;
        return _status(401);
      });
      await cleared.get('/api/incidents');
      await settle();

      expect(h.adapter.requests.single.headers['Authorization'], 'Bearer $_token');
      expect(cleared.adapter.requests.single.headers['Authorization'], 'Bearer $_token');

      expect(h.hookCalls, 0);
      expect(cleared.hookCalls, 0);
    });

    test('401 cho request không gửi Authorization → không đăng xuất', () async {
      final h = _Harness((_) async => _status(401));
      h.stored = null;

      await h.get('/api/incidents');
      await settle();

      expect(h.adapter.requests.single.headers.containsKey('Authorization'), isFalse);
      expect(h.hookCalls, 0);
    });

    test('mất mạng, timeout, 403, 5xx → không đăng xuất (giữ phiên offline như cũ)', () async {
      final offline = _Harness(_offline);
      final timeout = _Harness((options) async =>
          throw DioException.receiveTimeout(timeout: const Duration(seconds: 1), requestOptions: options));
      final forbidden = _Harness((_) async => _status(403));
      final server = _Harness((_) async => _status(500));
      final unavailable = _Harness((_) async => _status(503));

      for (final h in [offline, timeout, forbidden, server, unavailable]) {
        await h.get('/api/incidents');
      }
      await settle();

      for (final h in [offline, timeout, forbidden, server, unavailable]) {
        expect(h.adapter.requests, hasLength(1));
        expect(h.hookCalls, 0);
      }
    });

    test('nhiều 401 cùng lúc → chỉ đăng xuất một lần', () async {
      final logoutDone = Completer<void>();
      final h = _Harness((_) async => _status(401), hook: () => logoutDone.future);

      await Future.wait([
        for (var i = 0; i < 5; i++) h.get('/api/incidents?page=$i'),
      ]);
      await settle();
      expect(h.hookCalls, 1);

      // Đăng xuất xong (token bị xoá) mà còn 401 muộn của phiên cũ → vẫn không gọi lại
      h.stored = null;
      logoutDone.complete();
      await settle();
      await h.get('/api/incidents');
      await settle();
      expect(h.hookCalls, 1);
    });
  });

  group('ApiClient.probeSession (STOMP bị từ chối)', () {
    test('frame ERROR của STOMP → hỏi /api/auth/me → 401 → đăng xuất; gọi dày thì chỉ hỏi một lần', () async {
      final h = _Harness((_) async => _status(401));

      late StompClient client;
      final stomp = StompService(
        clientFactory: (config) => client = _InertClient(config),
        tokenReader: () async => _token,
      );
      stomp.onServerError = () {
        h.api.probeSession();
      };
      stomp.connect(guardId: 'guard-me', onNewIncident: (_) {}, onIncidentUpdate: (_) {});
      await settle();

      // Thư viện nối lại mỗi 4 s và mỗi lần bị từ chối lại gửi ERROR
      final rejected = StompFrame(command: 'ERROR', headers: {'message': 'Token không hợp lệ hoặc đã hết hạn'});
      client.config.onStompError(rejected);
      client.config.onStompError(rejected);
      client.config.onStompError(rejected);
      await settle();

      expect(h.adapter.requests, hasLength(1));
      expect(h.adapter.requests.single.uri.path, '/api/auth/me');
      expect(h.hookCalls, 1);
    });

    test('probeSession khi mất mạng hoặc token còn hiệu lực → không đăng xuất', () async {
      final offline = _Harness(_offline);
      final ok = _Harness((_) async => _status(200, _me));

      await offline.api.probeSession();
      await ok.api.probeSession();

      expect(offline.adapter.requests, hasLength(1));
      expect(ok.adapter.requests, hasLength(1));
      expect(offline.hookCalls, 0);
      expect(ok.hookCalls, 0);
    });
  });

  group('AuthProvider: phiên bị máy chủ từ chối', () {
    /// Nối như main.dart: hook của ApiClient → AuthProvider.expireSession().
    ({ApiClient api, AuthProvider auth, List<String> teardowns}) wire(
      Future<ResponseBody> Function(RequestOptions) respond,
    ) {
      final api = ApiClient();
      api.dio.httpClientAdapter = _FakeAdapter(respond);
      final teardowns = <String>[];
      final auth = AuthProvider(api, beforeClearAuth: () async => teardowns.add('teardown'));
      api.onUnauthorized = auth.expireSession;
      return (api: api, auth: auth, teardowns: teardowns);
    }

    test('restoreSession: /me trả 401 → đăng xuất một lần, xoá token, báo ở màn đăng nhập', () async {
      final w = wire((_) async => _status(401));

      await w.auth.restoreSession();
      await settle();

      expect(w.auth.isInitialized, isTrue);
      expect(w.auth.isAuthenticated, isFalse);
      expect(w.teardowns, ['teardown']);
      expect(await StorageHelper.getToken(), isNull);
      expect(await StorageHelper.getUser(), isNull);
      expect(w.auth.consumeSessionNotice(), ApiClient.sessionExpiredMessage);
      expect(w.auth.consumeSessionNotice(), isNull);
    });

    test('restoreSession: /me mất mạng hoặc 5xx → giữ phiên offline như cũ', () async {
      for (final respond in [_offline, (RequestOptions _) async => _status(500)]) {
        FlutterSecureStorage.setMockInitialValues({'guard_auth_token': _token});
        final w = wire(respond);

        await w.auth.restoreSession();
        await settle();

        expect(w.auth.isAuthenticated, isTrue);
        expect(w.teardowns, isEmpty);
        expect(await StorageHelper.getToken(), _token);
        expect(w.auth.consumeSessionNotice(), isNull);
      }
    });

    test('đang dùng app, nhiều API cùng trả 401 → teardown chạy một lần', () async {
      final w = wire((options) async =>
          options.uri.path == '/api/auth/me' ? _status(200, _me) : _status(401));
      await w.auth.restoreSession();
      expect(w.auth.isAuthenticated, isTrue);

      await Future.wait([
        for (var i = 0; i < 4; i++)
          w.api.dio.get('$_baseUrl/api/incidents?page=$i').then((_) {}, onError: (_) {}),
      ]);
      await settle();

      expect(w.teardowns, ['teardown']);
      expect(w.auth.isAuthenticated, isFalse);
      expect(w.auth.consumeSessionNotice(), ApiClient.sessionExpiredMessage);
    });

    testWidgets('về màn đăng nhập sau 401 → snackbar báo phiên hết hạn, hiện một lần', (tester) async {
      final w = wire((_) async => _status(401));
      await tester.runAsync(() async {
        await w.auth.restoreSession();
        await settle();
      });
      expect(w.auth.isAuthenticated, isFalse);

      Widget app() => MultiProvider(
            providers: [
              ChangeNotifierProvider(create: (_) => ThemeProvider()),
              ChangeNotifierProvider.value(value: w.auth),
            ],
            child: const MaterialApp(home: LoginScreen()),
          );
      await tester.pumpWidget(app());
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 500));

      expect(find.text(ApiClient.sessionExpiredMessage), findsOneWidget);
      expect(w.auth.consumeSessionNotice(), isNull);
    });

    test('bấm Đăng xuất bình thường → không hiện thông báo phiên hết hạn', () async {
      final w = wire((_) async => _status(200, _me));
      await w.auth.restoreSession();

      await w.auth.logout();

      expect(w.auth.isAuthenticated, isFalse);
      expect(w.auth.consumeSessionNotice(), isNull);
    });
  });
}

/// StompClient không mở socket; test gọi thẳng các callback trong config.
class _InertClient extends StompClient {
  _InertClient(StompConfig config) : super(config: config);

  @override
  void activate() {}

  @override
  void deactivate() {}
}
