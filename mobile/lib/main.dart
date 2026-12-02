import 'package:material_ui/material_ui.dart';
import 'package:provider/provider.dart';
import 'core/constants/app_colors.dart';
import 'core/constants/app_theme.dart';
import 'core/network/api_client.dart';
import 'core/notifications/local_notification_service.dart';
import 'core/notifications/guard_duty_service.dart';
import 'features/incident/widgets/guard_duty_watcher.dart';
import 'core/theme/theme_provider.dart';
import 'core/utils/storage_helper.dart';
import 'core/widgets/web_ambient_background.dart';
import 'features/auth/providers/auth_provider.dart';
import 'features/auth/services/guard_session_teardown.dart';
import 'features/auth/screens/login_screen.dart';
import 'features/incident/providers/incident_provider.dart';
import 'features/incident/services/incident_service.dart';
import 'features/incident/services/stomp_service.dart';
import 'features/map/providers/map_provider.dart';
import 'features/incident/screens/incident_list_screen.dart';
import 'features/incident/widgets/incident_offer_banner.dart';
import 'features/shift/providers/shift_provider.dart';
import 'features/shift/screens/guard_schedule_screen.dart';
import 'features/chat/providers/guard_chat_provider.dart';
import 'features/chat/services/guard_chat_service.dart';

import 'package:intl/date_symbol_data_local.dart';

/// Dùng để mở màn danh sách sự cố khi bảo vệ bấm vào thông báo sự cố (không có BuildContext lúc đó).
final GlobalKey<NavigatorState> appNavigatorKey = GlobalKey<NavigatorState>();

/// Về màn gốc rồi mở màn hình danh sách sự cố sau khi nhận lời mời (cùng cách với khi bấm thông báo).
void openIncidentListScreen() {
  final nav = appNavigatorKey.currentState;
  debugPrint('[NotificationTap] navigator ready=${nav != null}');
  if (nav == null) return;
  if (IncidentListScreen.switchToTab(IncidentFilterTab.claimed)) {
    return;
  }
  nav.popUntil((route) => route.isFirst);
  nav.push(
    MaterialPageRoute(
      builder: (_) =>
          const IncidentListScreen(initialTab: IncidentFilterTab.claimed),
    ),
  );
}

void main() async {
  WidgetsFlutterBinding.ensureInitialized();
  await initializeDateFormatting('vi', null);
  await StorageHelper.loadBaseUrl();
  LocalNotificationService.instance.onIncidentTap = (payload) {
    if (payload != null &&
        payload.startsWith(LocalNotificationService.cameraPayloadPrefix)) {
      debugPrint('[NotificationTap] camera health alert ($payload), keep current screen');
      return;
    }
    final nav = appNavigatorKey.currentState;
    debugPrint('[NotificationTap] navigator ready=${nav != null}');
    if (nav == null) return;
    // Về màn gốc rồi mở màn hình danh sách sự cố
    nav.popUntil((route) => route.isFirst);
    nav.push(MaterialPageRoute(builder: (_) => const IncidentListScreen()));
  };
  await LocalNotificationService.instance.init();
  GuardDutyService.instance.init();

  final apiClient = ApiClient();
  final stompService = StompService();
  final incidentService = IncidentService(apiClient);
  final guardChatService = GuardChatService(apiClient);
  final shiftProvider = ShiftProvider(apiClient);
  final incidentProvider = IncidentProvider(
    incidentService: incidentService,
    stompService: stompService,
  );
  // DEF-16: đăng xuất dọn STOMP + sự cố + ca theo thứ tự rồi mới xoá token.
  final sessionTeardown = GuardSessionTeardown(
    incidentProvider: incidentProvider,
    shiftProvider: shiftProvider,
  );

  runApp(
    MultiProvider(
      providers: [
        ChangeNotifierProvider(create: (_) => ThemeProvider()),
        ChangeNotifierProvider(
          create: (_) {
            final auth = AuthProvider(
              apiClient,
              beforeClearAuth: sessionTeardown.call,
            );
            // Máy chủ từ chối token đang lưu (401): đóng mọi màn đang mở rồi đăng xuất, AuthGate về màn đăng nhập
            apiClient.onUnauthorized = () {
              appNavigatorKey.currentState?.popUntil((route) => route.isFirst);
              return auth.expireSession();
            };
            // STOMP bị từ chối mà không có request REST nào → hỏi /me để đi chung đường 401 ở trên
            stompService.onServerError = () {
              apiClient.probeSession();
            };
            return auth..restoreSession();
          },
        ),
        ChangeNotifierProvider.value(value: shiftProvider),
        ChangeNotifierProvider(create: (_) => MapProvider(apiClient)),
        ChangeNotifierProvider.value(value: incidentProvider),
        ChangeNotifierProvider(
          create: (_) => GuardChatProvider(
            chatService: guardChatService,
            stompService: stompService,
          ),
        ),
      ],
      child: const GuardMobileApp(),
    ),
  );
}

class GuardMobileApp extends StatelessWidget {
  const GuardMobileApp({super.key});

  @override
  Widget build(BuildContext context) {
    final themeProvider = context.watch<ThemeProvider>();

    return MaterialApp(
      navigatorKey: appNavigatorKey,
      title: 'Guard Patrol Mobile',
      debugShowCheckedModeBanner: false,
      theme: AppTheme.lightTheme,
      darkTheme: AppTheme.darkTheme,
      themeMode: themeProvider.themeMode,
      home: const AuthGate(),
      // Banner lời mời xử lý sự cố nằm trên mọi màn hình; không có lời mời thì không hiện gì.
      builder: (context, child) => Stack(
        children: [
          const WebAmbientBackground(),
          child ?? const SizedBox.shrink(),
          IncidentOfferBanner(onClaimed: (_) => openIncidentListScreen()),
        ],
      ),
    );
  }
}

class AuthGate extends StatelessWidget {
  const AuthGate({super.key});

  @override
  Widget build(BuildContext context) {
    final authProvider = context.watch<AuthProvider>();

    // Initial session restoration splash
    if (!authProvider.isInitialized) {
      return Scaffold(
        backgroundColor: Colors.transparent,
        body: Center(
          child: Column(
            mainAxisAlignment: MainAxisAlignment.center,
            children: [
              const SizedBox(
                width: 32,
                height: 32,
                child: CircularProgressIndicator(
                  strokeWidth: 3,
                  color: AppColors.primaryLight,
                ),
              ),
              const SizedBox(height: 16),
              Text(
                'Khôi phục phiên đăng nhập...',
                style: TextStyle(
                  fontSize: 13,
                  color: AppColors.txtSecondary(context),
                ),
              ),
            ],
          ),
        ),
      );
    }

    if (authProvider.isAuthenticated) {
      return const GuardDutyWatcher(child: GuardScheduleScreen());
    }

    return const LoginScreen();
  }
}
