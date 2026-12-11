import 'dart:typed_data';

import 'package:dio/dio.dart';

import '../../../core/constants/api_endpoints.dart';
import '../../../core/network/api_client.dart';
import '../models/incident_model.dart';
import '../models/incident_on_site.dart';

class IncidentService {
  final ApiClient _apiClient;

  IncidentService(this._apiClient);

  /// Lấy danh sách sự cố đang active
  Future<List<IncidentModel>> getActiveIncidents({String? building}) async {
    final url = (building != null && building.isNotEmpty)
        ? ApiEndpoints.activeIncidents(building)
        : ApiEndpoints.activeIncidentsAll;

    final response = await _apiClient.dio.get(url);
    final rawData = response.data;

    if (rawData is List) {
      return rawData
          .map((item) => IncidentModel.fromJson(item as Map<String, dynamic>))
          .toList();
    }
    return [];
  }

  /// Lấy danh sách sự cố theo bộ lọc (hoặc tất cả)
  Future<List<IncidentModel>> getIncidents({String? building, String? status}) async {
    final url = ApiEndpoints.incidentsFiltered(building: building, status: status);
    final response = await _apiClient.dio.get(url);
    final rawData = response.data;

    if (rawData is List) {
      return rawData
          .map((item) => IncidentModel.fromJson(item as Map<String, dynamic>))
          .toList();
    }
    return [];
  }

  /// Tiếp nhận xử lý sự cố (Claim)
  Future<Map<String, dynamic>> claimIncident(String incidentId) async {
    final response = await _apiClient.dio.post(
      ApiEndpoints.claimIncident(incidentId),
    );
    if (response.data is Map<String, dynamic>) {
      return response.data as Map<String, dynamic>;
    }
    return {'success': true};
  }

  /// Từ chối lời mời xử lý sự cố (bước 1 phân phối theo đợt)
  Future<void> declineOffer(String incidentId) async {
    await _apiClient.dio.post(ApiEndpoints.declineOffer(incidentId));
  }

  Future<IncidentOnSiteResponse> confirmOnSite(
    String incidentId, {
    required Uint8List photo,
    required String reason,
  }) async {
    final response = await _apiClient.dio.post(
      ApiEndpoints.confirmIncidentOnSite(incidentId),
      data: FormData.fromMap({
        'image': MultipartFile.fromBytes(
          photo,
          filename: 'on-site.jpg',
          contentType: DioMediaType('image', 'jpeg'),
        ),
        'reason': reason,
      }),
    );
    return IncidentOnSiteResponse.fromJson(response.data as Map<String, dynamic>);
  }

  Future<IncidentModel> releaseIncident(String incidentId) async {
    final response = await _apiClient.dio.post(ApiEndpoints.releaseIncident(incidentId));
    return IncidentModel.fromJson(response.data as Map<String, dynamic>);
  }

  /// Báo cáo giải quyết sự cố (Resolve)
  Future<IncidentModel> resolveIncident(
    String incidentId, {
    required String outcome,
    required String resolutionCategory,
    String? resolutionNotes,
    String? evidenceImageUrl,
    String? falseAlarmReason,
  }) async {
    final response = await _apiClient.dio.post(
      ApiEndpoints.resolveIncident(incidentId),
      data: {
        'outcome': outcome,
        'resolutionCategory': resolutionCategory,
        'resolutionNotes': falseAlarmReason != null
            ? resolutionNotes
            : resolutionNotes ?? 'Bảo vệ đã kiểm tra và xử lý tại hiện trường',
        'evidenceImageUrl': evidenceImageUrl,
        if (falseAlarmReason != null) 'falseAlarmReason': falseAlarmReason,
      },
    );

    return IncidentModel.fromJson(response.data as Map<String, dynamic>);
  }
}
