const onSiteMethodLabels = {'CAMERA': 'Camera', 'MANUAL': 'Thủ công'};

const onSiteManualReasonLabels = {
  'BACKLIGHT': 'Ngược sáng',
  'FACE_COVERED': 'Che mặt',
  'TOO_FAR': 'Quá xa',
  'OTHER': 'Khác',
};

const onSiteCrosscheckLabels = {
  'PERSON_SEEN': 'Thấy người',
  'NO_PERSON': 'Không thấy người',
  'CAMERA_OFFLINE': 'Camera offline',
};

const falseAlarmReasonLabels = {
  'ANIMAL': 'Con vật',
  'HANGING_OBJECT': 'Rèm–vật treo',
  'LIGHTING': 'Ánh sáng',
  'OTHER': 'Khác',
};

Map<String, String> falseAlarmReasonsFor(String eventType) {
  if (eventType != 'ANIMAL_INTRUSION') return falseAlarmReasonLabels;
  return {...falseAlarmReasonLabels}..remove('ANIMAL');
}

class IncidentRelatedEvent {
  final String id;
  final String? eventId;
  final String? eventType;
  final String? cameraId;
  final DateTime? occurredAt;
  final String? snapshotKey;
  final String? cameraCode;

  IncidentRelatedEvent.fromJson(Map<String, dynamic> json)
    : id = (json['id'] ?? '').toString(),
      eventId = json['eventId']?.toString(),
      eventType = json['eventType']?.toString(),
      cameraId = json['cameraId']?.toString(),
      occurredAt = DateTime.tryParse(json['occurredAt']?.toString() ?? ''),
      snapshotKey = json['snapshotKey']?.toString(),
      cameraCode = json['cameraCode']?.toString();

  Map<String, dynamic> toJson() => {
    'id': id,
    'eventId': eventId,
    'eventType': eventType,
    'cameraId': cameraId,
    'occurredAt': occurredAt?.toIso8601String(),
    'snapshotKey': snapshotKey,
    'cameraCode': cameraCode,
  };
}

String? incidentEvidencePath(String? objectKey) {
  if (objectKey == null || objectKey.trim().isEmpty) return null;
  final key = objectKey.split('/').map(Uri.encodeComponent).join('/');
  return '/api/media/security-evidence/$key';
}

class IncidentOnSiteResponse {
  final String incidentId;
  final DateTime onSiteAt;
  final String? onSiteMethod;
  final String? onSiteManualReason;
  final String? onSiteManualImageKey;
  final String? onSiteCrosscheck;
  final bool imageStored;

  IncidentOnSiteResponse.fromJson(Map<String, dynamic> json)
    : incidentId = json['incidentId'] as String,
      onSiteAt = DateTime.parse(json['onSiteAt'] as String),
      onSiteMethod = json['onSiteMethod'] as String?,
      onSiteManualReason = json['onSiteManualReason'] as String?,
      onSiteManualImageKey = json['onSiteManualImageKey'] as String?,
      onSiteCrosscheck = json['onSiteCrosscheck'] as String?,
      imageStored = json['imageStored'] == true;

  Map<String, dynamic> get arrivalFields => {
    'onSiteAt': onSiteAt,
    'onSiteMethod': onSiteMethod,
    'onSiteManualReason': onSiteManualReason,
    'onSiteManualImageKey': onSiteManualImageKey,
    if (onSiteCrosscheck != null) 'onSiteCrosscheck': onSiteCrosscheck,
  };
}
