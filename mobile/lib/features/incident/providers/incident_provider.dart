import 'dart:async';
import 'package:dio/dio.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart' show WidgetsBinding;
import 'dart:ui' show AppLifecycleState;
import 'package:intl/intl.dart';
import '../../../core/notifications/local_notification_service.dart';
import '../../../core/network/api_client.dart';
import '../../../core/utils/storage_helper.dart';
import '../models/incident_action_errors.dart';
import '../models/incident_model.dart';
import '../models/incident_offer_model.dart';
import '../services/incident_service.dart';
import '../services/stomp_service.dart';

class IncidentProvider extends ChangeNotifier {
  final IncidentService incidentService;
  final StompService stompService;

  IncidentProvider({
    required this.incidentService,
    required this.stompService,
  }) {
    stompService.onConnectionChange = () {
      notifyListeners();
    };
    // Kết nối lại: tải lại sự cố đang mở, bù các cảnh báo phát trong lúc mất kết nối (DEF-21)
    stompService.onReconnected = () {
      if (!_g2DetailUpdates.isClosed) _g2DetailUpdates.add(null);
      loadActiveIncidents();
    };
  }

  final _g2DetailUpdates = StreamController<Map<String, dynamic>?>.broadcast();

  /// Cập nhật STOMP cho chi tiết G2. Null yêu cầu tải lại sau khi kết nối lại.
  Stream<Map<String, dynamic>?> get g2DetailUpdates => _g2DetailUpdates.stream;

  // ═══════════════ MULTI-INCIDENT STATE ═══════════════

  /// Hàng đợi cảnh báo: sắp xếp theo severity (3 -> 2 -> 1),
  /// trong cùng severity -> FIFO (thời gian đến trước hiện trước)
  final List<IncidentModel> _alertQueue = [];
  List<IncidentModel> get alertQueue => List.unmodifiable(_alertQueue);

  /// Cảnh báo đầu hàng đợi đang hiển thị
  IncidentModel? get currentAlert =>
      _alertQueue.isNotEmpty ? _alertQueue.first : null;

  /// Incident mà guard hiện tại đang xử lý (đã claim)
  IncidentModel? _activeIncident;
  IncidentModel? get activeIncident => _activeIncident;

  /// Tổng số sự cố chưa xử lý trong hàng đợi
  int get pendingCount => _alertQueue.length;

  /// Danh sách ID cảnh báo đã được bảo vệ dọn dẹp/ẩn tạm trên thiết bị
  final Set<String> _clearedAlertIds = <String>{};
  bool _clearedIdsLoaded = false;
  Set<String> get clearedAlertIds => Set.unmodifiable(_clearedAlertIds);
  int get clearedCount => _clearedAlertIds.length;
  bool isAlertCleared(String id) => _clearedAlertIds.contains(id);

  /// Danh sách ID sự cố tạm đã bị backend xoá (AI xác minh muộn hợp lệ / gộp trùng)
  final Set<String> _deletedIncidentIds = <String>{};
  bool isIncidentDeleted(String id) => _deletedIncidentIds.contains(id);

  /// Guard có đang xử lý 1 sự cố nào không
  bool get isHandlingIncident => _activeIncident != null;

  bool _isClaimLoading = false;
  bool get isClaimLoading => _isClaimLoading;

  bool _isResolveLoading = false;
  bool get isResolveLoading => _isResolveLoading;

  int _g2StateRevision = 0;
  bool _isFetchingActive = false;
  bool get isFetchingActive => _isFetchingActive;

  String? _errorMessage;
  String? get errorMessage => _errorMessage;

  String? _peerClaimNotice;
  String? get peerClaimNotice => _peerClaimNotice;

  Timer? _debounceSortTimer;

  // ═══════════════ OFFER STATE (bước 1 phân phối theo đợt) ═══════════════

  static const String claimConflictMessage = 'Đã có người nhận';
  static const String notOfferedMessage = 'Sự cố đang được mời bảo vệ khác';

  // G3–G5 (V154): mã lỗi 403 khi bảo vệ không đủ điều kiện nhận sự cố; câu dự phòng khi backend không gửi message
  static const String notOnShiftCode = 'INCIDENT_CLAIM_NOT_ON_SHIFT';
  static const String subjectConflictCode = 'INCIDENT_CLAIM_SUBJECT_CONFLICT';
  static const String claimLimitCode = 'INCIDENT_CLAIM_LIMIT_REACHED';
  static const String notOnShiftMessage =
      'Bạn không trong ca trực nên không thể nhận sự cố này';
  static const String subjectConflictMessage =
      'Bạn là người bị camera nhận diện trong sự cố này nên không thể tự nhận xử lý';
  static const String claimLimitMessage =
      'Bạn đang giữ đủ số sự cố tối đa, hãy hoàn tất sự cố đang xử lý trước khi nhận thêm';

  /// Sự cố bị khoá nút nhận vì bảo vệ không trong ca / là người bị nhận diện → câu báo khi bấm nhận.
  /// LIMIT_REACHED không khoá vĩnh viễn (xử lý xong sự cố đang giữ là nhận được).
  final Map<String, String> _claimBlocked = {};

  /// Lời mời đang chờ trả lời của bảo vệ hiện tại, theo incidentId. Mỗi lời mời có timer tới deadline.
  final Map<String, IncidentOfferModel> _offers = {};
  final Map<String, Timer> _offerTimers = {};

  /// Lời mời đang chờ, hạn gần nhất trước.
  List<IncidentOfferModel> get offers =>
      _offers.values.toList()..sort((a, b) => a.deadline.compareTo(b.deadline));

  IncidentOfferModel? get currentOffer =>
      offers.isNotEmpty ? offers.first : null;

  bool hasOfferFor(String incidentId) => _offers.containsKey(incidentId);

  /// Khoá nút claim: sự cố đang mời bảo vệ khác (STEP1) và bảo vệ này không có lời mời.
  /// dispatchStage null (backend cũ) = BROADCAST → không khoá.
  bool isClaimLockedFor(IncidentModel incident) =>
      _claimBlocked.containsKey(incident.id) ||
      (incident.isNew &&
          incident.isOfferPhase &&
          !_offers.containsKey(incident.id));

  /// Lý do khoá nút nhận của sự cố: không trong ca / là người bị nhận diện, còn lại là đang mời bảo vệ khác.
  String claimLockMessageFor(IncidentModel incident) =>
      _claimBlocked[incident.id] ?? notOfferedMessage;

  bool _isDeclineLoading = false;
  bool get isDeclineLoading => _isDeclineLoading;

  bool get isStompConnected => stompService.isConnected;

  void clearErrorMessage() {
    _errorMessage = null;
    notifyListeners();
  }

  void clearPeerClaimNotice() {
    _peerClaimNotice = null;
    notifyListeners();
  }

  // ═══════════════ WEBSOCKET INITIALIZATION ═══════════════

  /// Tăng mỗi lần disconnectStomp(): initStomp() đang chờ đọc user mà phiên đã bị ngắt thì không kết nối (DEF-16).
  int _stompSession = 0;

  void initStomp({String? building}) async {
    final session = _stompSession;
    // Đã đăng nhập và bắt đầu nhận cảnh báo → xin quyền hiển thị thông báo hệ thống (Android 13+ / iOS).
    LocalNotificationService.instance.requestPermission();
    final currentUser = await StorageHelper.getUser();
    if (session != _stompSession) {
      debugPrint(
        '[STOMP] initStomp cancelled: disconnected while reading user',
      );
      return;
    }
    stompService.connect(
      building: building,
      guardId: currentUser?.id,
      onNewIncident: _onNewIncidentReceived,
      onIncidentUpdate: _onIncidentUpdateReceived,
      onOfferMessage: handleOfferMessage,
      onCameraAlert: handleCameraAlert,
    );
  }

  void disconnectStomp() {
    _stompSession++;
    stompService.disconnect();
    _clearOffers();
  }

  /// Đăng xuất: xoá dữ liệu sự cố của phiên cũ — lời mời, hàng đợi cảnh báo, sự cố đang xử lý, các câu báo.
  void clearSessionData() {
    _debounceSortTimer?.cancel();
    _clearOffers();
    _alertQueue.clear();
    _claimBlocked.clear();
    _clearedAlertIds.clear();
    _clearedIdsLoaded = false;
    _activeIncident = null;
    _peerClaimNotice = null;
    _errorMessage = null;
    notifyListeners();
  }

  Future<void> ensureClearedAlertsLoaded() async {
    if (_clearedIdsLoaded) return;
    final currentUser = await StorageHelper.getUser();
    if (currentUser != null && currentUser.id.isNotEmpty) {
      final saved = await StorageHelper.getClearedAlertIds(currentUser.id);
      _clearedAlertIds
        ..clear()
        ..addAll(saved);
    }
    _clearedIdsLoaded = true;
  }

  Future<void> clearAlerts(Iterable<String> ids) async {
    final idList = ids.where((id) => id.isNotEmpty).toList();
    if (idList.isEmpty) return;
    await ensureClearedAlertsLoaded();
    _clearedAlertIds.addAll(idList);
    _alertQueue.removeWhere((i) => _clearedAlertIds.contains(i.id));
    for (final id in idList) {
      LocalNotificationService.instance.cancelIncident(id);
    }
    final currentUser = await StorageHelper.getUser();
    if (currentUser != null && currentUser.id.isNotEmpty) {
      await StorageHelper.saveClearedAlertIds(currentUser.id, _clearedAlertIds);
    }
    notifyListeners();
  }

  Future<void> restoreClearedAlerts() async {
    _clearedAlertIds.clear();
    _clearedIdsLoaded = true;
    final currentUser = await StorageHelper.getUser();
    if (currentUser != null && currentUser.id.isNotEmpty) {
      await StorageHelper.saveClearedAlertIds(currentUser.id, _clearedAlertIds);
    }
    notifyListeners();
    await loadActiveIncidents();
  }

  Future<void> restoreSingleAlert(String id) async {
    if (!_clearedAlertIds.remove(id)) return;
    final currentUser = await StorageHelper.getUser();
    if (currentUser != null && currentUser.id.isNotEmpty) {
      await StorageHelper.saveClearedAlertIds(currentUser.id, _clearedAlertIds);
    }
    notifyListeners();
    await loadActiveIncidents();
  }

  /// Lấy danh sách sự cố đang active từ backend khi mở app
  Future<void> loadActiveIncidents({String? building}) async {
    final g2StateRevision = _g2StateRevision;
    _isFetchingActive = true;
    _errorMessage = null;
    notifyListeners();

    try {
      await ensureClearedAlertsLoaded();
      final activeList = await incidentService.getActiveIncidents(
        building: building,
      );
      final currentUser = await StorageHelper.getUser();
      if (g2StateRevision != _g2StateRevision) return;
      final returnedIds = activeList.map((e) => e.id).toSet();

      _alertQueue.removeWhere((i) => !returnedIds.contains(i.id));
      final active = _activeIncident;
      if (active != null &&
          (!returnedIds.contains(active.id) ||
              (active.isG2 &&
                  !activeList.any((incident) =>
                      incident.id == active.id && incident.isHeldBy(currentUser?.id))))) {
        _activeIncident = null;
      }

      for (final incident in activeList) {
        if (incident.isClaimed &&
            currentUser != null &&
            incident.claimedById == currentUser.id) {
          _activeIncident = incident;
        } else if (incident.isNew && !_clearedAlertIds.contains(incident.id)) {
          final index = _alertQueue.indexWhere((i) => i.id == incident.id);
          if (index == -1) {
            _alertQueue.add(incident);
          } else if (incident.isG2) {
            _alertQueue[index] = incident;
          }
        }
        if (incident.isG2 && !incident.isNew) {
          _alertQueue.removeWhere((queued) => queued.id == incident.id);
        }
      }
      _sortQueue();
    } catch (e) {
      debugPrint('[IncidentProvider] Error loading active incidents: $e');
    } finally {
      _isFetchingActive = false;
      notifyListeners();
    }
  }

  // ═══════════════ STOMP EVENT HANDLERS ═══════════════

  void _onNewIncidentReceived(IncidentModel incident) {
    if (_clearedAlertIds.contains(incident.id)) {
      return;
    }
    debugPrint(
      '[IncidentProvider] received incident ${incident.id} (${incident.eventType}), '
      'lifecycle=${WidgetsBinding.instance.lifecycleState}',
    );
    // K8: đã có trong hàng đợi thì cập nhật severity / dispatchStage trước khi bỏ qua bản trùng
    // (vd. cảnh báo broadcast tới sau khi bảo vệ đã thấy sự cố lúc STEP1).
    final existingIdx = _alertQueue.indexWhere((i) => i.id == incident.id);
    if (existingIdx >= 0) {
      final wasOfferPhase = _alertQueue[existingIdx].isOfferPhase;
      if (_mergeDispatchInfo(
        existingIdx,
        incident.severity,
        incident.dispatchStage,
      )) {
        // STEP1 → BROADCAST: bảo vệ này giờ mới nhận được, báo như sự cố mới
        if (wasOfferPhase && !_alertQueue[existingIdx].isOfferPhase) {
          _showSystemNotification(_alertQueue[existingIdx]);
        }
        _sortQueue();
        notifyListeners();
      }
    }
    // Tránh trùng lặp ID
    if (_alertQueue.any((i) => i.id == incident.id)) return;
    if (_activeIncident?.id == incident.id) return;

    _alertQueue.add(incident);

    // Debounce sort khi nhiều cảnh báo ập tới cùng lúc (< 300ms)
    _debounceSortTimer?.cancel();
    _debounceSortTimer = Timer(const Duration(milliseconds: 250), () {
      _sortQueue();
      notifyListeners();
    });

    // Báo rung thiết bị
    try {
      HapticFeedback.heavyImpact();
    } catch (_) {}

    _showSystemNotification(incident);

    notifyListeners();
  }

  /// Luôn hiện thông báo hệ thống (kể cả khi app đang mở): banner trong app chỉ có ở màn bản đồ,
  /// bảo vệ đang ở màn khác (Lịch Trực…) sẽ không thấy gì nếu chỉ dựa vào banner.
  /// Chỉ hiện khi còn phiên đăng nhập.
  Future<void> _showSystemNotification(IncidentModel incident) async {
    final user = await StorageHelper.getUser();
    if (user == null) {
      debugPrint('[IncidentProvider] skip system notification: no session');
      return;
    }

    final parts = <String>[
      incident.eventTypeDisplay,
      incident.areaName ?? 'Khu vực chưa rõ',
      if (incident.detectedAt != null)
        DateFormat('HH:mm').format(incident.detectedAt!.toLocal()),
    ];
    await LocalNotificationService.instance.showIncident(
      incidentId: incident.id,
      title: 'Sự cố an ninh mới',
      body: parts.join(' · '),
    );
  }

  /// V151: Nhận cảnh báo mất / khôi phục kết nối camera livestream qua kênh riêng /topic/guards/{id}/camera-alerts.
  /// Chỉ hiện thông báo hệ thống để bảo vệ đang trực nắm thông tin, không đưa vào hàng đợi sự cố _alertQueue.
  Future<void> handleCameraAlert(Map<String, dynamic> alert) async {
    final cameraId = alert['cameraId']?.toString();
    if (cameraId == null || cameraId.isEmpty) return;
    final event = (alert['event'] ?? '').toString();

    if (event == 'CAMERA_ONLINE') {
      await LocalNotificationService.instance.cancelCameraOffline(cameraId);
      return;
    }
    if (event != 'CAMERA_OFFLINE') return;

    final user = await StorageHelper.getUser();
    if (user == null) {
      debugPrint('[IncidentProvider] skip camera notification: no session');
      return;
    }

    final cameraCode = (alert['cameraCode'] ?? '').toString().trim();
    final cameraName = (alert['cameraName'] ?? '').toString().trim();
    final camLabel =
        cameraName.isNotEmpty &&
            cameraCode.isNotEmpty &&
            cameraName.toUpperCase() != cameraCode.toUpperCase()
        ? '$cameraName ($cameraCode)'
        : (cameraName.isNotEmpty
              ? cameraName
              : (cameraCode.isNotEmpty ? cameraCode : 'Camera'));

    final areaName = (alert['areaName'] ?? '').toString().trim();
    final building = (alert['building'] ?? '').toString().trim();
    final floor = (alert['floor'] ?? '').toString().trim();
    final offlineRaw =
        alert['offlineSince']?.toString() ?? alert['timestamp']?.toString();
    String? timeText;
    if (offlineRaw != null && offlineRaw.isNotEmpty) {
      final parsed = DateTime.tryParse(offlineRaw);
      if (parsed != null) {
        timeText = DateFormat('HH:mm').format(parsed.toLocal());
      }
    }

    final parts = <String>[
      camLabel,
      if (areaName.isNotEmpty) areaName,
      if (building.isNotEmpty) building,
      if (floor.isNotEmpty) floor,
      ?timeText,
    ];

    await LocalNotificationService.instance.showCameraOffline(
      cameraId: cameraId,
      title: 'Camera mất kết nối đột ngột',
      body: parts.join(' · '),
    );
  }

  void _onIncidentUpdateReceived(Map<String, dynamic> update) async {
    final incidentId = (update['incidentId'] ?? update['id'])?.toString();
    if (incidentId == null) return;

    final newStatus = (update['status'] ?? '').toString();
    final isDeleted = update['deleted'] == true ||
        newStatus == 'DELETED' ||
        update['mergedIntoIncidentId'] != null;
    final isArrivalUpdate = update['onSiteAt'] != null && !update.containsKey('claimedById');
    final isReleaseUpdate = newStatus == 'NEW' &&
        update.containsKey('claimedById') &&
        update['claimedById'] == null;
    if (isReleaseUpdate) {
      final current = _activeIncident?.id == incidentId ? _activeIncident : null;
      if (current != null) {
        _applyReleasedIncident(IncidentModel.fromJson({
          ...current.toJson(),
          ...update,
          'onSiteManualImageKey': null,
        }));
      }
    } else if (isArrivalUpdate && _activeIncident?.id == incidentId) {
      final current = _activeIncident!;
      if (current.claimedById == update['onSiteById']?.toString()) {
        recordOnSiteSnapshot(IncidentModel.fromJson({...current.toJson(), ...update}));
      }
    }
    if (!_g2DetailUpdates.isClosed) _g2DetailUpdates.add(update);
    // V129: AI xác minh danh tính muộn -> backend cập nhật / tự đóng sự cố cũ và gửi kèm identityNotice.
    // Chỉ báo cho bảo vệ đang thấy sự cố (trong hàng đợi hoặc đang xử lý); hiện câu báo, không rung, không còi.
    final identityNotice = update['identityNotice']?.toString();
    final identityRelevant =
        identityNotice != null &&
        (_alertQueue.any((i) => i.id == incidentId) ||
            _activeIncident?.id == incidentId);
    _applyIdentityFields(incidentId, update);
    final currentUser = await StorageHelper.getUser();

    // Sự cố đã có người tiếp nhận, xử lý xong hoặc bị xoá → gỡ thông báo hệ thống của sự cố đó.
    if (newStatus == 'CLAIMED' || newStatus.startsWith('RESOLVED') || isDeleted) {
      LocalNotificationService.instance.cancelIncident(incidentId);
      // K8: và gỡ lời mời của sự cố đó
      _removeOffer(incidentId);
    }

    // 0. Đọc thêm severity / dispatchStage (backend cũ không gửi → bỏ qua)
    final severity = update['severity']?.toString();
    final dispatchStage = update['dispatchStage']?.toString();
    if (severity != null || dispatchStage != null) {
      final idx = _alertQueue.indexWhere((i) => i.id == incidentId);
      if (idx >= 0) {
        if (_mergeDispatchInfo(idx, severity, dispatchStage)) {
          _sortQueue();
          notifyListeners();
        }
      } else if (!isReleaseUpdate &&
          (newStatus.isEmpty || newStatus == 'NEW') &&
          dispatchStage?.toUpperCase() == 'STEP1' &&
          _activeIncident?.id != incidentId) {
        // Bảo vệ không được mời: chỉ thêm vào danh sách (nút claim bị khoá), không rung, không thông báo
        _alertQueue.add(
          IncidentModel.fromJson({
            ...update,
            'id': incidentId,
            'status': 'NEW',
          }),
        );
        _sortQueue();
        notifyListeners();
      }
    }

    // 1. Nếu có người khác Claim
    if (newStatus == 'CLAIMED' && !isArrivalUpdate) {
      final claimantId = update['claimedById']?.toString();
      final claimantName =
          update['claimedByName']?.toString() ?? 'Đồng đội khác';

      // Nếu không phải chính guard này
      if (currentUser == null || claimantId != currentUser.id) {
        final removedCount = _alertQueue
            .where((i) => i.id == incidentId)
            .length;
        if (removedCount > 0) {
          _alertQueue.removeWhere((i) => i.id == incidentId);
          _peerClaimNotice = 'Sự cố đã được $claimantName tiếp nhận.';
          notifyListeners();
        }
      }
    }

    // 2. Nếu sự cố đã được Resolved hoặc bị backend xoá hẳn (xác minh muộn / gộp trùng)
    if (newStatus.startsWith('RESOLVED') || isDeleted) {
      if (isDeleted) {
        _deletedIncidentIds.add(incidentId);
      }
      _alertQueue.removeWhere((i) => i.id == incidentId);
      if (_activeIncident?.id == incidentId) {
        _activeIncident = null;
      }
      notifyListeners();
    }

    // 3. Câu báo xác minh danh tính muộn (vd. "Sự cố người lạ ... đã tự đóng: AI xác minh ... có quyền ra vào.")
    if (identityRelevant) {
      _peerClaimNotice = identityNotice;
      notifyListeners();
    }
  }

  /// V129: cập nhật loại sự cố / nội dung / ảnh bằng chứng khi AI nhận ra người sau cảnh báo người lạ (backend gửi eventType, resolutionNotes, imageUrl).
  void _applyIdentityFields(String incidentId, Map<String, dynamic> update) {
    final eventType = update['eventType']?.toString();
    final notes = update['resolutionNotes']?.toString();
    final imageUrl = update['imageUrl']?.toString();
    if (update['identityUpdate'] != true ||
        (eventType == null && notes == null && imageUrl == null)) {
      return;
    }
    final idx = _alertQueue.indexWhere((i) => i.id == incidentId);
    if (idx >= 0) {
      _alertQueue[idx] = _alertQueue[idx].copyWith(
        eventType: eventType,
        resolutionNotes: notes,
        imageUrl: imageUrl,
      );
    }
    if (_activeIncident?.id == incidentId) {
      _activeIncident = _activeIncident!.copyWith(
        eventType: eventType,
        resolutionNotes: notes,
        imageUrl: imageUrl,
      );
    }
    if (idx >= 0 || _activeIncident?.id == incidentId) {
      notifyListeners();
    }
  }

  /// Sắp xếp hàng đợi theo thời gian gần nhất (detectedAt DESC), cùng thời gian -> severity DESC
  void _sortQueue() {
    _alertQueue.sort((a, b) {
      final aTime = a.detectedAt ?? DateTime.fromMillisecondsSinceEpoch(0);
      final bTime = b.detectedAt ?? DateTime.fromMillisecondsSinceEpoch(0);
      final timeCompare = bTime.compareTo(aTime);
      if (timeCompare != 0) return timeCompare;

      final serverCompare = b.severityLevel.compareTo(a.severityLevel);
      if (serverCompare != 0) return serverCompare;
      return b.severityWeight.compareTo(a.severityWeight);
    });
  }

  // ═══════════════ USER ACTIONS ═══════════════

  /// Guard bấm "Bỏ qua" sự cố đang hiện -> Đẩy xuống cuối hàng đợi
  void dismissCurrentAlert() {
    if (_alertQueue.isEmpty) return;
    final dismissed = _alertQueue.removeAt(0);
    _alertQueue.add(dismissed);
    notifyListeners();
  }

  /// Guard bấm "Tiếp nhận & Dẫn đường"
  Future<bool> claimIncident(String incidentId) async {
    if (_isClaimLoading) return false;
    _isClaimLoading = true;
    _errorMessage = null;
    notifyListeners();

    try {
      await incidentService.claimIncident(incidentId);

      // Chuyển incident sang active
      final idx = _alertQueue.indexWhere((i) => i.id == incidentId);
      final currentUser = await StorageHelper.getUser();
      // Bản ghi đang nằm ở vị trí idx sau khi chờ getUser (có thể không còn là sự cố vừa nhận)
      final atIdx = (idx >= 0 && idx < _alertQueue.length)
          ? _alertQueue[idx]
          : null;
      final offer = _offers[incidentId];
      _removeOffer(incidentId);

      if (idx >= 0 && idx < _alertQueue.length) {
        final claimed = _alertQueue[idx].copyWith(
          status: 'CLAIMED',
          claimedById: currentUser?.id,
          claimedByName: currentUser?.fullName,
          claimedAt: DateTime.now(),
        );
        _activeIncident = claimed;
        _alertQueue.removeAt(idx);
      } else if (offer != null) {
        _activeIncident = offer.toIncident().copyWith(
          status: 'CLAIMED',
          claimedById: currentUser?.id,
          claimedByName: currentUser?.fullName,
          claimedAt: DateTime.now(),
        );
      } else {
        _activeIncident = IncidentModel(
          id: incidentId,
          cameraCode: 'CAM-ACTIVE',
          eventType: 'SECURITY_ALERT',
          status: 'CLAIMED',
          claimedById: currentUser?.id,
          claimedByName: currentUser?.fullName,
          claimedAt: DateTime.now(),
        );
      }
      // Vá phòng ngừa: idx lấy trước await nên có thể trỏ nhầm sự cố khác nếu trong lúc chờ hàng đợi được thêm
      // hoặc sắp xếp lại. Tìm lại theo incidentId: sự cố vừa nhận phải là active (CLAIMED) và không còn sót trong
      // hàng đợi; sự cố bị lấy nhầm ở vị trí idx được trả lại hàng đợi. Sự cố vẫn còn trong hàng đợi (idx không còn
      // hợp lệ vì hàng đợi ngắn đi) → lấy dữ liệu từ hàng đợi thay cho bản tạm CAM-ACTIVE.
      if (_activeIncident?.id != incidentId ||
          _alertQueue.any((i) => i.id == incidentId)) {
        final latestIdx = _alertQueue.indexWhere((i) => i.id == incidentId);
        final source = latestIdx >= 0
            ? _alertQueue[latestIdx]
            : offer?.toIncident();
        _activeIncident =
            (source ??
                    IncidentModel(
                      id: incidentId,
                      cameraCode: 'CAM-ACTIVE',
                      eventType: 'SECURITY_ALERT',
                      status: 'NEW',
                    ))
                .copyWith(
                  status: 'CLAIMED',
                  claimedById: currentUser?.id,
                  claimedByName: currentUser?.fullName,
                  claimedAt: DateTime.now(),
                );
        if (atIdx != null &&
            atIdx.id != incidentId &&
            !_alertQueue.any((i) => i.id == atIdx.id)) {
          _alertQueue.add(atIdx);
          _sortQueue();
        }
      }
      _alertQueue.removeWhere((i) => i.id == incidentId);
      if (_activeIncident?.isG2 == true) _g2StateRevision++;
      return true;
    } on DioException catch (e) {
      // 409 Conflict: Người khác đã claim
      if (e.response?.statusCode == 409) {
        _alertQueue.removeWhere((i) => i.id == incidentId);
        _errorMessage = ApiClient.formatError(e);
        // K8: gỡ lời mời; message server nếu có, không có thì "Đã có người nhận"
        _removeOffer(incidentId);
        _errorMessage = conflictMessageFrom(e.response?.data);
      } else if (e.response?.statusCode == 403 &&
          isNotOfferedError(e.response?.data)) {
        // 403 INCIDENT_NOT_OFFERED: sự cố đang ở STEP1 và bảo vệ này không (còn) được mời → khoá nút claim
        _removeOffer(incidentId);
        final idx = _alertQueue.indexWhere((i) => i.id == incidentId);
        if (idx >= 0) {
          _alertQueue[idx] = _alertQueue[idx].copyWith(dispatchStage: 'STEP1');
        }
        _errorMessage = notOfferedMessage;
      } else if (e.response?.statusCode == 403 &&
          claimNotAllowedCode(e.response?.data) != null) {
        // 403 G3–G5: hiện message backend; NOT_ON_SHIFT / SUBJECT_CONFLICT khoá nút nhận của sự cố này
        final code = claimNotAllowedCode(e.response?.data)!;
        final message = serverMessageOr(
          e.response?.data,
          claimNotAllowedFallback(code),
        );
        if (code != claimLimitCode) {
          _claimBlocked[incidentId] = message;
        }
        _errorMessage = message;
      } else {
        _errorMessage = ApiClient.formatError(e);
      }
      return false;
    } catch (e) {
      _errorMessage = 'Không thể tiếp nhận sự cố: $e';
      return false;
    } finally {
      _isClaimLoading = false;
      notifyListeners();
    }
  }

  /// Câu báo lỗi 409 khi claim: message server trả về nếu có, không có thì "Đã có người nhận".
  static String conflictMessageFrom(dynamic body) {
    if (body is Map) {
      final message = body['message']?.toString().trim();
      if (message != null && message.isNotEmpty) return message;
    }
    return claimConflictMessage;
  }

  /// Mã lỗi G3–G5 trong body 403 (field errorCode hoặc code); không phải 3 mã này → null (xử lý như lỗi chung).
  static String? claimNotAllowedCode(dynamic body) {
    if (body is! Map) return null;
    for (final key in const ['errorCode', 'code']) {
      final value = body[key]?.toString();
      if (value == notOnShiftCode ||
          value == subjectConflictCode ||
          value == claimLimitCode) {
        return value;
      }
    }
    return null;
  }

  /// Câu dự phòng tiếng Việt theo mã G3–G5.
  static String claimNotAllowedFallback(String code) {
    switch (code) {
      case notOnShiftCode:
        return notOnShiftMessage;
      case subjectConflictCode:
        return subjectConflictMessage;
      default:
        return claimLimitMessage;
    }
  }

  /// message của backend nếu có, không có thì {@code fallback}.
  static String serverMessageOr(dynamic body, String fallback) {
    if (body is Map) {
      final message = body['message']?.toString().trim();
      if (message != null && message.isNotEmpty) return message;
    }
    return fallback;
  }

  /// Body lỗi của backend có mã INCIDENT_NOT_OFFERED (field errorCode hoặc code).
  static bool isNotOfferedError(dynamic body) {
    if (body is! Map) return false;
    return body['errorCode']?.toString() == 'INCIDENT_NOT_OFFERED' ||
        body['code']?.toString() == 'INCIDENT_NOT_OFFERED';
  }

  /// Guard bấm "Từ chối" lời mời. Thành công hoặc lời mời không còn (404/409) → ẩn lời mời.
  Future<bool> declineOffer(String incidentId) async {
    if (_isDeclineLoading) return false;
    _isDeclineLoading = true;
    _errorMessage = null;
    notifyListeners();

    try {
      await incidentService.declineOffer(incidentId);
      _removeOffer(incidentId);
      return true;
    } on DioException catch (e) {
      final statusCode = e.response?.statusCode;
      if (statusCode == 404 || statusCode == 409) {
        _removeOffer(incidentId);
      }
      _errorMessage = ApiClient.formatError(e);
      return false;
    } catch (e) {
      _errorMessage = 'Không thể từ chối lời mời: $e';
      return false;
    } finally {
      _isDeclineLoading = false;
      notifyListeners();
    }
  }

  // ═══════════════ OFFER HANDLERS ═══════════════

  /// Message trên /topic/guards/{id}/offers, phân biệt bằng field type.
  void handleOfferMessage(Map<String, dynamic> raw) {
    final data = IncidentOfferModel.unwrap(raw);
    final type = data['type']?.toString().toUpperCase();
    if (type == IncidentOfferModel.typeOffer) {
      final offer = IncidentOfferModel.fromJson(data);
      if (offer != null) _onOfferReceived(offer);
    } else if (type == IncidentOfferModel.typeCancelled) {
      final incidentId = (data['incidentId'] ?? data['id'])?.toString();
      if (incidentId != null && incidentId.isNotEmpty) {
        _removeOffer(incidentId, offerId: data['offerId']?.toString());
      }
    } else {
      debugPrint('[IncidentProvider] ignore offer message with type=$type');
    }
  }

  void _onOfferReceived(IncidentOfferModel offer) {
    final id = offer.incidentId;
    // Đã hết hạn khi tới nơi, hoặc bảo vệ đang xử lý chính sự cố này → bỏ qua
    if (!offer.deadline.isAfter(DateTime.now())) return;
    if (_activeIncident?.id == id) return;

    _offers[id] = offer;
    _offerTimers[id]?.cancel();
    _offerTimers[id] = Timer(offer.remaining(DateTime.now()), () {
      _offerTimers.remove(id);
      // Chỉ hết hạn đúng lời mời đã đặt timer (không xoá lời mời mới hơn cho cùng sự cố)
      if (_offers[id]?.offerId == offer.offerId) _removeOffer(id);
    });

    // Sự cố hiện trong hàng đợi của bảo vệ được mời (nút claim không bị khoá vì có lời mời)
    final idx = _alertQueue.indexWhere((i) => i.id == id);
    if (idx >= 0) {
      _mergeDispatchInfo(idx, offer.severity, 'STEP1');
    } else {
      _alertQueue.add(offer.toIncident());
    }
    _sortQueue();

    try {
      HapticFeedback.heavyImpact();
    } catch (_) {}

    final lifecycle = WidgetsBinding.instance.lifecycleState;
    if (lifecycle != null && lifecycle != AppLifecycleState.resumed) {
      _showOfferNotification(offer);
    }
    notifyListeners();
  }

  Future<void> _showOfferNotification(IncidentOfferModel offer) async {
    final user = await StorageHelper.getUser();
    if (user == null) return;
    final incident = offer.toIncident();
    final parts = <String>[
      incident.eventTypeDisplay,
      offer.areaName ?? 'Khu vực chưa rõ',
      'trả lời trước ${DateFormat('HH:mm:ss').format(offer.deadline.toLocal())}',
    ];
    await LocalNotificationService.instance.showIncident(
      incidentId: offer.incidentId,
      title: 'Bạn được mời xử lý sự cố',
      body: parts.join(' · '),
    );
  }

  /// Ẩn lời mời (bị huỷ, hết hạn, đã claim, đã từ chối). offerId khác lời mời đang giữ → bỏ qua (message cũ).
  void _removeOffer(String incidentId, {String? offerId}) {
    final current = _offers[incidentId];
    if (current == null) return;
    if (offerId != null &&
        current.offerId != null &&
        offerId != current.offerId) {
      return;
    }
    _offers.remove(incidentId);
    _offerTimers.remove(incidentId)?.cancel();
    LocalNotificationService.instance.cancelIncident(incidentId);
    notifyListeners();
  }

  void _clearOffers() {
    for (final timer in _offerTimers.values) {
      timer.cancel();
    }
    _offerTimers.clear();
    _offers.clear();
  }

  /// Cập nhật severity / dispatchStage của sự cố trong hàng đợi. Trả true nếu có thay đổi.
  bool _mergeDispatchInfo(int idx, String? severity, String? dispatchStage) {
    final current = _alertQueue[idx];
    final newSeverity = severity ?? current.severity;
    final newStage = dispatchStage ?? current.dispatchStage;
    if (newSeverity == current.severity && newStage == current.dispatchStage) {
      return false;
    }
    // Không sắp xếp ở đây để idx của nơi gọi còn đúng; nơi gọi tự gọi _sortQueue()
    _alertQueue[idx] = current.copyWith(
      severity: newSeverity,
      dispatchStage: newStage,
    );
    return true;
  }

  @visibleForTesting
  void receiveIncidentForTest(IncidentModel incident) =>
      _onNewIncidentReceived(incident);

  @visibleForTesting
  void receiveUpdateForTest(Map<String, dynamic> update) =>
      _onIncidentUpdateReceived(update);

  void recordOnSiteSnapshot(IncidentModel incident) {
    final active = _activeIncident;
    if (active?.id != incident.id || active?.claimedById != incident.claimedById) return;
    _g2StateRevision++;
    _activeIncident = incident;
    notifyListeners();
  }

  void _applyReleasedIncident(IncidentModel released) {
    _g2StateRevision++;
    if (_activeIncident?.id == released.id) _activeIncident = null;
    _alertQueue.removeWhere((incident) => incident.id == released.id);
    if (released.isNew && !_clearedAlertIds.contains(released.id)) {
      _alertQueue.add(released);
      _sortQueue();
    }
    notifyListeners();
  }

  Future<IncidentModel?> releaseIncident(String incidentId) async {
    _errorMessage = null;
    try {
      final released = await incidentService.releaseIncident(incidentId);
      _applyReleasedIncident(released);
      return released;
    } on DioException catch (error) {
      _errorMessage = incidentReleaseError(error);
      return null;
    } catch (_) {
      _errorMessage = 'Không thể trả lại sự cố. Vui lòng thử lại.';
      return null;
    }
  }

  /// Guard hoàn tất xử lý sự cố (Submit resolution)
  Future<bool> resolveIncident({
    String? incidentId,
    required String outcome,
    required String resolutionCategory,
    String? resolutionNotes,
    String? evidenceImageUrl,
    String? falseAlarmReason,
  }) async {
    final targetId = incidentId ?? _activeIncident?.id;
    if (targetId == null || _isResolveLoading) return false;

    _isResolveLoading = true;
    _errorMessage = null;
    notifyListeners();

    try {
      final resolved = await incidentService.resolveIncident(
        targetId,
        outcome: outcome,
        resolutionCategory: resolutionCategory,
        resolutionNotes: resolutionNotes,
        evidenceImageUrl: evidenceImageUrl,
        falseAlarmReason: falseAlarmReason,
      );

      if (_activeIncident?.id == targetId) {
        if (_activeIncident!.isG2) _g2StateRevision++;
        _activeIncident = null;
      }
      _alertQueue.removeWhere((i) => i.id == resolved.id);
      return true;
    } on DioException catch (e) {
      _errorMessage = incidentResolutionError(e);
      return false;
    } catch (e) {
      _errorMessage = 'Lỗi gửi báo cáo xử lý: $e';
      return false;
    } finally {
      _isResolveLoading = false;
      notifyListeners();
    }
  }

  @override
  void dispose() {
    _debounceSortTimer?.cancel();
    _clearOffers();
    stompService.disconnect();
    unawaited(_g2DetailUpdates.close());
    super.dispose();
  }
}
