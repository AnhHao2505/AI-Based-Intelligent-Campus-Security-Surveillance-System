import 'package:material_ui/material_ui.dart';
import 'package:latlong2/latlong.dart';

class AreaPinModel {
  final String id;
  final String name;
  final String areaLevel;
  final int? areaAccessLevel;
  final String? building;
  final String? floor;
  final int? floorOrder;
  final double centerLatitude;
  final double centerLongitude;
  final bool isActive;

  const AreaPinModel({
    required this.id,
    required this.name,
    required this.areaLevel,
    this.areaAccessLevel,
    this.building,
    this.floor,
    this.floorOrder,
    required this.centerLatitude,
    required this.centerLongitude,
    required this.isActive,
  });

  factory AreaPinModel.fromJson(Map<String, dynamic> json) {
    return AreaPinModel(
      id: json['id']?.toString() ?? '',
      name: json['name']?.toString() ?? 'Khu vực',
      areaLevel: json['areaLevel']?.toString() ?? 'PUBLIC',
      areaAccessLevel: json['areaAccessLevel'] != null
          ? int.tryParse(json['areaAccessLevel'].toString())
          : null,
      building: json['building']?.toString(),
      floor: json['floor']?.toString(),
      centerLatitude: (json['centerLatitude'] as num?)?.toDouble() ?? 0.0,
      centerLongitude: (json['centerLongitude'] as num?)?.toDouble() ?? 0.0,
      isActive: json['isActive'] == true,
    );
  }

  LatLng get latLng => LatLng(centerLatitude, centerLongitude);

  /// Cấp của ghim tạm sự cố khi không biết cấp khu (sự cố không khớp khu nào, payload không mang cấp). Không phải
  /// cấp nghiệp vụ: hiển thị "Chưa xác định cấp", màu / icon mặc định (xám). Không đoán cấp.
  static const String unknownLevel = 'UNSPECIFIED';

  // V83 (gộp loại 19/10): PUBLIC / CONFIDENTIAL / HIGHLY_CONFIDENTIAL, nhãn trùng web.
  // INTERNAL_CONFIDENTIAL và CONFIDENTIAL_CONTACT_REQUIRED là tên cũ, hiển thị như Bảo mật.
  String get levelDisplayName {
    switch (areaLevel) {
      case 'PUBLIC':
        return 'Công khai (Cấp 1)';
      case 'CONFIDENTIAL':
      case 'INTERNAL_CONFIDENTIAL':
      case 'CONFIDENTIAL_CONTACT_REQUIRED':
        return 'Bảo mật (Cấp 2)';
      case 'HIGHLY_CONFIDENTIAL':
        return 'Bảo mật cao (Cấp 3)';
      case unknownLevel:
        return 'Chưa xác định cấp';
      default:
        return 'Cấp $areaLevel';
    }
  }

  Color get levelColor => levelColorOf(areaLevel);

  /// Màu theo mã cấp khu — nguồn duy nhất cho ghim khu ([levelColor]) và chú giải bản đồ (CampusMapLegend).
  static Color levelColorOf(String areaLevel) {
    switch (areaLevel) {
      case 'PUBLIC':
        return const Color(0xFF10B981); // Emerald Green
      case 'CONFIDENTIAL':
      case 'INTERNAL_CONFIDENTIAL':
      case 'CONFIDENTIAL_CONTACT_REQUIRED':
        return const Color(0xFFF59E0B); // Amber (đồng bộ màu Bảo mật trên web)
      case 'HIGHLY_CONFIDENTIAL':
        return const Color(0xFFEF4444); // Red
      default:
        return const Color(0xFF6B7280); // Gray
    }
  }

  IconData get levelIcon {
    switch (areaLevel) {
      case 'PUBLIC':
        return Icons.lock_open_rounded;
      case 'CONFIDENTIAL':
      case 'INTERNAL_CONFIDENTIAL':
      case 'CONFIDENTIAL_CONTACT_REQUIRED':
        return Icons.security_rounded;
      case 'HIGHLY_CONFIDENTIAL':
        return Icons.shield_rounded;
      default:
        return Icons.location_on_rounded;
    }
  }

  String get locationSubtitle {
    final parts = <String>[];
    final b = building?.trim() ?? '';
    final f = floor?.trim() ?? '';
    // API đã trả tên có tiền tố ("Tòa Epsilon", "Tầng Trệt") -> chỉ thêm tiền tố khi tên chưa có
    if (b.isNotEmpty) {
      parts.add(withPrefix(b, 'Tòa', const ['tòa', 'toà', 'toa']));
    }
    if (f.isNotEmpty) parts.add(withPrefix(f, 'Tầng', const ['tầng', 'tang']));
    return parts.isEmpty ? 'Khuôn viên ngoài trời' : parts.join(' • ');
  }

  /// Thêm [prefix] trước [name] trừ khi [name] đã bắt đầu bằng một trong [existing] (không phân biệt hoa thường).
  static String withPrefix(String name, String prefix, List<String> existing) {
    final lower = name.toLowerCase();
    final hasPrefix = existing.any(
      (p) => lower == p || lower.startsWith('$p '),
    );
    return hasPrefix ? name : '$prefix $name';
  }
}
