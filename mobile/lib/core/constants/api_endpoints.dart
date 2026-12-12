class ApiEndpoints {
  static const String deployedBaseUrl =
      'https://ai-based-intelligent-campus-security-surveillanc-production.up.railway.app';

  // Candidate URLs for automatic discovery (deployed Railway, USB adb reverse, LAN Wi-Fi, emulator, web)
  static const List<String> candidateBaseUrls = [
    deployedBaseUrl,
    'http://127.0.0.1:8080',
    'http://localhost:8080',
    'http://192.168.1.6:8080',
    'http://192.168.1.7:8080',
    'http://10.0.2.2:8080',
  ];

  // Default base URL:
  // - Deployed Railway backend by default
  static String defaultBaseUrl = deployedBaseUrl;

  static String baseUrl = defaultBaseUrl;

  // Auth endpoints
  static String get login => '$baseUrl/api/auth/login';
  static String get me => '$baseUrl/api/auth/me';

  // Guard Shifts & Schedule endpoints
  static String get myShifts => '$baseUrl/api/guard-shifts/my-shifts';
  static String checkIn(String shiftId) =>
      '$baseUrl/api/guard-shifts/$shiftId/check-in';
  static String checkOut(String shiftId) =>
      '$baseUrl/api/guard-shifts/$shiftId/check-out';
  static String availableSubstitutes(String shiftId) =>
      '$baseUrl/api/guard-shifts/$shiftId/available-substitutes';
  static String availableSwapShifts(String shiftId) =>
      '$baseUrl/api/guard-shifts/$shiftId/available-swap-shifts';
  static String get shiftRequests => '$baseUrl/api/guard-shift-requests';
  static String get myShiftRequests =>
      '$baseUrl/api/guard-shift-requests/my-requests';

  // Area & Map endpoints
  static String get areaMapPins => '$baseUrl/api/areas/map-pins';
  static String areaMapPinsByBuilding(String building) =>
      '$baseUrl/api/areas/map-pins?building=$building';

  // Tham số ước tính thời gian lộ trình (WALKING_SPEED_MPS, FLOOR_CHANGE_SECONDS — V123)
  static String get routeSettings =>
      '$baseUrl/api/system-configurations/route-settings';

  // WebSocket endpoint
  static String get wsSecurity =>
      '${baseUrl.replaceFirst('http', 'ws')}/ws-security';

  // Incidents endpoints (tất cả bảo vệ đều nhận danh sách cảnh báo, không lọc theo ca)
  static String get incidentsAll => '$baseUrl/api/incidents';
  static String incidentsFiltered({String? building, String? status}) {
    final params = <String>[];
    if (building != null && building.isNotEmpty) {
      params.add('building=$building');
    }
    if (status != null && status.isNotEmpty) params.add('status=$status');
    return params.isEmpty
        ? '$baseUrl/api/incidents'
        : '$baseUrl/api/incidents?${params.join('&')}';
  }

  static String get activeIncidentsAll => '$baseUrl/api/incidents/active';
  static String activeIncidents(String building) =>
      '$baseUrl/api/incidents/active?building=$building';
  static String claimIncident(String incidentId) =>
      '$baseUrl/api/incidents/$incidentId/claim';
  static String confirmIncidentOnSite(String incidentId) =>
      '$baseUrl/api/incidents/$incidentId/on-site';
  static String releaseIncident(String incidentId) =>
      '$baseUrl/api/incidents/$incidentId/release';
  static String resolveIncident(String incidentId) =>
      '$baseUrl/api/incidents/$incidentId/resolve';
  static String declineOffer(String incidentId) =>
      '$baseUrl/api/incidents/$incidentId/offers/decline';

  // Guard Chat endpoints
  static String get guardChatGuards => '$baseUrl/api/guard-chat/guards';
  static String guardChatMessages(String peerId, {int limit = 50}) =>
      '$baseUrl/api/guard-chat/messages?peerId=$peerId&size=$limit';
  static String get guardChatSendMessage => '$baseUrl/api/guard-chat/messages';
  static String get guardChatSendImage =>
      '$baseUrl/api/guard-chat/messages/image';
  static String guardChatMarkRead(String peerId) =>
      '$baseUrl/api/guard-chat/read/$peerId';
  static String get guardChatUnreadCount =>
      '$baseUrl/api/guard-chat/unread-count';
}
