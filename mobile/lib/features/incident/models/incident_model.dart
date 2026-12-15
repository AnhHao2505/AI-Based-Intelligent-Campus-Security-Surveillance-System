import 'incident_on_site.dart';

const _g2EventTypes = {'SUSPICIOUS_MOVING_OBJECT', 'ANIMAL_INTRUSION'};

class IncidentModel {
  final String id;
  final String? eventId;
  final String cameraCode;
  final String? cameraName;
  final String? cameraType;
  final String? areaId;
  final String? areaName;
  final String? building;
  final String? floor;
  final double? mapLatitude;
  final double? mapLongitude;
  final int? mapFloorOrder;
  final String eventType;
  final String? imageUrl;
  final DateTime? detectedAt;
  final String status;
  final String? claimedById;
  final String? claimedByName;
  final DateTime? claimedAt;
  final String? resolvedById;
  final String? resolvedByName;
  final DateTime? resolvedAt;
  final String? outcome;
  final String? resolutionCategory;
  final String? resolutionNotes;
  final String? evidenceImageUrl;
  final int version;
  final String? radioChannel;
  /// Mức nghiêm trọng do server tính (MEDIUM / HIGH / CRITICAL). Null với backend cũ hoặc dữ liệu cũ.
  final String? severity;
  /// Giai đoạn phân phối: STEP1 (đang mời bảo vệ được chọn) / BROADCAST. Null = BROADCAST.
  final String? dispatchStage;
  final bool requiresOnSite;
  final DateTime? onSiteAt;
  final String? onSiteByName;
  final String? onSiteMethod;
  final String? onSiteManualReason;
  final String? onSiteManualImageKey;
  final String? onSiteCrosscheck;
  final String? falseAlarmReason;
  final List<IncidentRelatedEvent> relatedEvents;

  IncidentModel({
    required this.id,
    this.eventId,
    required this.cameraCode,
    this.cameraName,
    this.cameraType,
    this.areaId,
    this.areaName,
    this.building,
    this.floor,
    this.mapLatitude,
    this.mapLongitude,
    this.mapFloorOrder,
    required this.eventType,
    this.imageUrl,
    this.detectedAt,
    required this.status,
    this.claimedById,
    this.claimedByName,
    this.claimedAt,
    this.resolvedById,
    this.resolvedByName,
    this.resolvedAt,
    this.outcome,
    this.resolutionCategory,
    this.resolutionNotes,
    this.evidenceImageUrl,
    this.version = 0,
    this.radioChannel,
    this.severity,
    this.dispatchStage,
    this.requiresOnSite = false,
    this.onSiteAt,
    this.onSiteByName,
    this.onSiteMethod,
    this.onSiteManualReason,
    this.onSiteManualImageKey,
    this.onSiteCrosscheck,
    this.falseAlarmReason,
    this.relatedEvents = const [],
  });

  /// Mức của severity server: CRITICAL 3, HIGH 2, MEDIUM 1; null nếu không có hoặc không nhận ra.
  int? get serverSeverityRank {
    switch (severity?.toUpperCase()) {
      case 'CRITICAL':
        return 3;
      case 'HIGH':
        return 2;
      case 'MEDIUM':
        return 1;
      default:
        return null;
    }
  }

  /// Mức nghiêm trọng dùng để sắp xếp và tô màu: severity server, thiếu thì dùng severityWeight cũ.
  int get severityLevel => serverSeverityRank ?? severityWeight;

  /// Đang mời bảo vệ được chọn (STEP1). Null hoặc giá trị khác coi như BROADCAST.
  bool get isOfferPhase => dispatchStage?.toUpperCase() == 'STEP1';

  /// So sánh ưu tiên: severityLevel giảm dần, severityWeight cũ làm tie-break. 0 = ngang nhau,
  /// nơi gọi tự thêm tiêu chí thời gian.
  static int comparePriority(IncidentModel a, IncidentModel b) {
    final levelCompare = b.severityLevel.compareTo(a.severityLevel);
    if (levelCompare != 0) return levelCompare;
    return b.severityWeight.compareTo(a.severityWeight);
  }

  /// Trọng số theo loại sự cố, dùng làm dự phòng và phân hạng phụ.
  /// Vẫn nhận tên cũ cho sự cố lưu trước V95; sai khung giờ tính như vào trái phép.
  int get severityWeight {
    switch (eventType.toUpperCase()) {
      case 'UNAUTHORIZED_PERSON':
      case 'UNAUTHORIZED_ACCESS':
      case 'UNAUTHORIZED':
      case 'ACCESS_OUT_OF_TIME':
      case 'OUT_OF_TIME':
      case 'FACE_SPOOF':
      case 'FACE_SPOOFING':
        return 3; // 🔴 CỰC KỲ NGUY CẤP (Critical)
      case 'PERSON_INTRUSION':
      case 'INTRUSION':
      case 'AFTER_HOURS_ACCESS':
      case 'AFTER_HOURS_PRESENCE':
      case 'AFTER_HOURS':
        return 2; // 🟠 MỨC ĐỘ CAO (High)
      case 'SUSPICIOUS_MOVING_OBJECT':
      case 'SUSPICIOUS_MOTION':
      case 'MOVING_OBJECT':
      case 'TAILGATING':
      case 'TAILGATING_SUSPECTED':
        return 2; // 🟠 MỨC ĐỘ CAO (High)
      case 'ANIMAL_INTRUSION':
        return serverSeverityRank ?? 1; // MEDIUM khi bản ghi thiếu severity.
      case 'UNKNOWN_PERSON':
      case 'UNKNOWN':
      default:
        return 1; // 🟣 CẢNH BÁO (Warning / Medium)
    }
  }

  /// Nhãn theo mức server (K8): 3 / 2 / 1, cùng chữ với nhãn theo severityWeight.
  static String _severityLabelOfLevel(int level) {
    if (level == 3) return 'CỰC KỲ NGUY CẤP';
    if (level == 2) return 'MỨC ĐỘ CAO';
    return 'CẢNH BÁO';
  }

  String get severityLabel {
    // K8: có severity server thì nhãn theo severity server; không có thì theo severityWeight như cũ
    final serverRank = serverSeverityRank;
    if (serverRank != null) return _severityLabelOfLevel(serverRank);
    switch (severityWeight) {
      case 3:
        return 'CỰC KỲ NGUY CẤP';
      case 2:
        return 'MỨC ĐỘ CAO';
      case 1:
      default:
        return 'CẢNH BÁO';
    }
  }

  /// Nhãn đầy đủ của loại sự cố, cùng chữ với AccessResult (backend); tên cũ hiển thị theo nhãn của mã mới tương ứng.
  String get eventTypeDisplay {
    switch (eventType.toUpperCase()) {
      case 'UNAUTHORIZED_PERSON':
      case 'UNAUTHORIZED_ACCESS':
      case 'UNAUTHORIZED':
      case 'ACCESS_OUT_OF_TIME': // sai khung giờ tính như không có quyền (03/11)
      case 'OUT_OF_TIME':
        return 'Không có quyền';
      case 'UNKNOWN_PERSON':
      case 'UNKNOWN':
        return 'Đối tượng không xác định';
      case 'PERSON_INTRUSION': // backend chuẩn hoá AFTER_HOURS_* / INTRUSION thành PERSON_INTRUSION
      case 'INTRUSION':
      case 'AFTER_HOURS_ACCESS':
      case 'AFTER_HOURS_PRESENCE':
      case 'AFTER_HOURS':
        return 'Đột nhập sau giờ hoạt động';
      case 'SUSPICIOUS_MOVING_OBJECT':
      case 'SUSPICIOUS_MOTION':
      case 'MOVING_OBJECT':
        return 'Vật thể chuyển động bất thường';
      case 'ANIMAL_INTRUSION':
        return 'Động vật xâm nhập khu vực';
      case 'DISGUISED_PERSON':
        return 'Người hóa trang động vật';
      case 'FACE_SPOOF':
      case 'FACE_SPOOFING':
        return 'Giả mạo khuôn mặt';
      case 'TAILGATING':
      case 'TAILGATING_SUSPECTED':
        return 'Bám đuôi / đi kèm trái phép';
      case 'AUTHORIZED_PERSON':
        return 'Hợp lệ';
      default:
        return eventType;
    }
  }

  bool get isG2 => _g2EventTypes.contains(eventType);
  bool get needsOnSite => isG2 && requiresOnSite && onSiteAt == null;

  bool isHeldBy(String? guardId) =>
      isClaimed && guardId != null && claimedById == guardId;

  bool canConfirmOnSite(String? guardId) => needsOnSite && isHeldBy(guardId);

  bool get isNew => status == 'NEW';
  bool get isClaimed => status == 'CLAIMED';
  bool get isResolved => status.startsWith('RESOLVED');

  /// Bản ghi tạm đã được gộp vào sự cố khác (không nên hiển thị như một sự cố riêng).
  bool get isMergedPlaceholder =>
      (resolutionNotes ?? '').trimLeft().toLowerCase().startsWith('đã gộp vào sự cố');

  /// Nhãn tiếng Việt cho kết quả xử lý (outcome).
  String get outcomeDisplay {
    switch (outcome?.toUpperCase()) {
      case 'DISMISSED':
        return 'Bác bỏ';
      case 'VERIFIED':
        return 'Đã xác minh';
      default:
        return status == 'RESOLVED_DISMISSED' ? 'Bác bỏ' : 'Đã xác minh';
    }
  }

  /// True khi sự cố do hệ thống AI tự đóng (không có bảo vệ xử lý).
  bool get isAutoClosedByAi {
    final hasResolver = resolvedByName != null && resolvedByName!.trim().isNotEmpty;
    if (hasResolver) return false;
    final notes = (resolutionNotes ?? '').toLowerCase();
    return notes.contains('tự đóng: ai') || notes.contains('ai xác minh');
  }

  /// Chuỗi mô tả trạng thái đã đóng sự cố (phân biệt AI tự đóng với bảo vệ giải quyết).
  String get resolvedSummaryText {
    if (isAutoClosedByAi) {
      return 'Hệ thống AI tự đóng ($outcomeDisplay)';
    }
    final resolver = resolvedByName?.trim();
    if (resolver != null && resolver.isNotEmpty) {
      return 'Đã giải quyết bởi $resolver ($outcomeDisplay)';
    }
    if (status == 'RESOLVED_DISMISSED') {
      return 'Hệ thống tự đóng ($outcomeDisplay)';
    }
    return 'Đã giải quyết bởi Bảo vệ ($outcomeDisplay)';
  }

  /// Sự cố phát sinh từ camera Hành lang (CORRIDOR, không gắn Area).
  bool get isCorridor =>
      cameraType?.toUpperCase() == 'CORRIDOR' ||
      ((areaId == null || areaId!.isEmpty) && (areaName == null || areaName!.trim().isEmpty));

  /// Tên vị trí hiển thị: ưu tiên areaName cho Phòng; nếu CORRIDOR (areaName rỗng) dùng cameraName.
  String get displayLocationName {
    if (areaName != null && areaName!.trim().isNotEmpty) {
      return areaName!.trim();
    }
    if (cameraName != null && cameraName!.trim().isNotEmpty) {
      return cameraName!.trim();
    }
    return 'Chưa rõ khu vực';
  }

  /// Phụ đề Tòa • Tầng cho hành lang / khu vực nếu có.
  String? get displayBuildingFloor {
    final parts = <String>[
      if (building != null && building!.trim().isNotEmpty) building!.trim(),
      if (floor != null && floor!.trim().isNotEmpty) floor!.trim(),
    ];
    return parts.isEmpty ? null : parts.join(' • ');
  }

  factory IncidentModel.fromJson(Map<String, dynamic> json) {
    DateTime? parseDate(dynamic v) {
      if (v == null) return null;
      if (v is DateTime) return v;
      try {
        return DateTime.parse(v.toString());
      } catch (_) {
        return null;
      }
    }

    double? parseDouble(dynamic v) {
      if (v == null) return null;
      if (v is num) return v.toDouble();
      return double.tryParse(v.toString());
    }

    int? parseInt(dynamic v) {
      if (v == null) return null;
      if (v is int) return v;
      if (v is num) return v.toInt();
      return int.tryParse(v.toString());
    }

    final events = json['relatedEvents'];
    return IncidentModel(
      id: (json['id'] ?? json['incidentId'] ?? '').toString(),
      eventId: json['eventId']?.toString() ?? json['event_id']?.toString(),
      cameraCode: (json['cameraCode'] ?? json['camera_code'] ?? 'CAM-UNKNOWN').toString(),
      cameraName: json['cameraName']?.toString() ?? json['camera_name']?.toString(),
      cameraType: json['cameraType']?.toString() ?? json['camera_type']?.toString(),
      areaId: json['areaId']?.toString(),
      areaName: json['areaName']?.toString() ?? json['area_name']?.toString(),
      building: json['building']?.toString(),
      floor: json['floor']?.toString(),
      mapLatitude: parseDouble(json['mapLatitude'] ?? json['map_latitude']),
      mapLongitude: parseDouble(json['mapLongitude'] ?? json['map_longitude']),
      mapFloorOrder: parseInt(json['mapFloorOrder'] ?? json['map_floor_order']),
      eventType: (json['eventType'] ?? json['event_type'] ?? 'SECURITY_ALERT').toString(),
      imageUrl: json['imageUrl']?.toString() ?? json['image_url']?.toString(),
      detectedAt: parseDate(json['detectedAt'] ?? json['detected_at']),
      status: (json['status'] ?? 'NEW').toString(),
      claimedById: json['claimedById']?.toString(),
      claimedByName: json['claimedByName']?.toString(),
      claimedAt: parseDate(json['claimedAt']),
      resolvedById: json['resolvedById']?.toString(),
      resolvedByName: json['resolvedByName']?.toString(),
      resolvedAt: parseDate(json['resolvedAt']),
      outcome: json['outcome']?.toString(),
      resolutionCategory: json['resolutionCategory']?.toString(),
      resolutionNotes: json['resolutionNotes']?.toString() ?? json['details']?.toString(),
      evidenceImageUrl: json['evidenceImageUrl']?.toString(),
      version: json['version'] is int ? json['version'] as int : int.tryParse(json['version']?.toString() ?? '0') ?? 0,
      radioChannel: json['radioChannel']?.toString(),
      severity: json['severity']?.toString(),
      dispatchStage: json['dispatchStage']?.toString(),
      requiresOnSite: json['requiresOnSite'] == true,
      onSiteAt: parseDate(json['onSiteAt']),
      onSiteByName: json['onSiteByName']?.toString(),
      onSiteMethod: json['onSiteMethod']?.toString(),
      onSiteManualReason: json['onSiteManualReason']?.toString(),
      onSiteManualImageKey: json['onSiteManualImageKey']?.toString(),
      onSiteCrosscheck: json['onSiteCrosscheck']?.toString(),
      falseAlarmReason: json['falseAlarmReason']?.toString(),
      relatedEvents: events is List
          ? List.unmodifiable(events.whereType<Map<String, dynamic>>().map(IncidentRelatedEvent.fromJson))
          : const [],
    );
  }

  Map<String, dynamic> toJson() {
    return {
      'id': id,
      'eventId': eventId,
      'cameraCode': cameraCode,
      'cameraName': cameraName,
      'cameraType': cameraType,
      'areaId': areaId,
      'areaName': areaName,
      'building': building,
      'floor': floor,
      'mapLatitude': mapLatitude,
      'mapLongitude': mapLongitude,
      'mapFloorOrder': mapFloorOrder,
      'eventType': eventType,
      'imageUrl': imageUrl,
      'detectedAt': detectedAt?.toIso8601String(),
      'status': status,
      'claimedById': claimedById,
      'claimedByName': claimedByName,
      'claimedAt': claimedAt?.toIso8601String(),
      'resolvedById': resolvedById,
      'resolvedByName': resolvedByName,
      'resolvedAt': resolvedAt?.toIso8601String(),
      'outcome': outcome,
      'resolutionCategory': resolutionCategory,
      'resolutionNotes': resolutionNotes,
      'evidenceImageUrl': evidenceImageUrl,
      'version': version,
      'radioChannel': radioChannel,
      'severity': severity,
      'dispatchStage': dispatchStage,
      'requiresOnSite': requiresOnSite,
      'onSiteAt': onSiteAt?.toIso8601String(),
      'onSiteByName': onSiteByName,
      'onSiteMethod': onSiteMethod,
      'onSiteManualReason': onSiteManualReason,
      'onSiteManualImageKey': onSiteManualImageKey,
      'onSiteCrosscheck': onSiteCrosscheck,
      'falseAlarmReason': falseAlarmReason,
      'relatedEvents': relatedEvents.map((event) => event.toJson()).toList(),
    };
  }

  IncidentModel copyWith({
    String? id,
    String? eventId,
    String? cameraCode,
    String? cameraName,
    String? cameraType,
    String? areaId,
    String? areaName,
    String? building,
    String? floor,
    double? mapLatitude,
    double? mapLongitude,
    int? mapFloorOrder,
    String? eventType,
    String? imageUrl,
    DateTime? detectedAt,
    String? status,
    String? claimedById,
    String? claimedByName,
    DateTime? claimedAt,
    String? resolvedById,
    String? resolvedByName,
    DateTime? resolvedAt,
    String? outcome,
    String? resolutionCategory,
    String? resolutionNotes,
    String? evidenceImageUrl,
    int? version,
    String? radioChannel,
    String? severity,
    String? dispatchStage,
  }) {
    return IncidentModel(
      id: id ?? this.id,
      eventId: eventId ?? this.eventId,
      cameraCode: cameraCode ?? this.cameraCode,
      cameraName: cameraName ?? this.cameraName,
      cameraType: cameraType ?? this.cameraType,
      areaId: areaId ?? this.areaId,
      areaName: areaName ?? this.areaName,
      building: building ?? this.building,
      floor: floor ?? this.floor,
      mapLatitude: mapLatitude ?? this.mapLatitude,
      mapLongitude: mapLongitude ?? this.mapLongitude,
      mapFloorOrder: mapFloorOrder ?? this.mapFloorOrder,
      eventType: eventType ?? this.eventType,
      imageUrl: imageUrl ?? this.imageUrl,
      detectedAt: detectedAt ?? this.detectedAt,
      status: status ?? this.status,
      claimedById: claimedById ?? this.claimedById,
      claimedByName: claimedByName ?? this.claimedByName,
      claimedAt: claimedAt ?? this.claimedAt,
      resolvedById: resolvedById ?? this.resolvedById,
      resolvedByName: resolvedByName ?? this.resolvedByName,
      resolvedAt: resolvedAt ?? this.resolvedAt,
      outcome: outcome ?? this.outcome,
      resolutionCategory: resolutionCategory ?? this.resolutionCategory,
      resolutionNotes: resolutionNotes ?? this.resolutionNotes,
      evidenceImageUrl: evidenceImageUrl ?? this.evidenceImageUrl,
      version: version ?? this.version,
      radioChannel: radioChannel ?? this.radioChannel,
      severity: severity ?? this.severity,
      dispatchStage: dispatchStage ?? this.dispatchStage,
      requiresOnSite: requiresOnSite,
      onSiteAt: onSiteAt,
      onSiteByName: onSiteByName,
      onSiteMethod: onSiteMethod,
      onSiteManualReason: onSiteManualReason,
      onSiteManualImageKey: onSiteManualImageKey,
      onSiteCrosscheck: onSiteCrosscheck,
      falseAlarmReason: falseAlarmReason,
      relatedEvents: relatedEvents,
    );
  }
}
