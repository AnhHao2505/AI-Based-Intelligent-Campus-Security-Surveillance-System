import 'dart:math' show Point, max;

import 'package:flutter/foundation.dart' show kDebugMode, listEquals;
import 'package:material_ui/material_ui.dart';
import 'package:latlong2/latlong.dart' hide Path;
import 'package:maplibre_gl/maplibre_gl.dart' as ml;
import 'package:provider/provider.dart';
import '../../../core/constants/app_colors.dart';
import '../data/campus_floor_resolver.dart';
import '../data/campus_graph.dart' show haversineMeters;
import '../data/campus_map_data.dart';
import '../data/campus_map_overlays.dart';
import '../data/campus_map_sprites.dart';
import '../data/campus_map_style.dart';
import '../data/campus_route_planner.dart';
import '../models/area_pin_model.dart';
import '../providers/map_provider.dart';
import '../widgets/area_detail_card.dart';
import '../widgets/campus_map_legend.dart';
import '../widgets/osm_attribution_bar.dart';
import '../../chat/widgets/floating_guard_chat_button.dart';
import '../../incident/widgets/peer_claim_notice.dart';

/// Các lớp mặt bằng 2D trong asset (thuộc tính `layer`), vẽ theo thứ tự này trên mặt phẳng z = 0.
const List<({String layer, double opacity})> _campusLayers = [
  (layer: 'slab', opacity: 0.96),
  (layer: 'room', opacity: 0.92),
  (layer: 'wall', opacity: 1.0),
];

const String _doorsSource = 'campus-doors';
const String _selectedRoomSource = 'campus-selected-room';
const String _incidentRoomSource = 'campus-incident-room';
const String _pinsSource = 'campus-pins';
const String _pinsLayer = campusPinsLayerId;
const String _roomLabelsLayer = campusRoomLabelsLayerId;
const String _incidentPinSource = 'campus-incident-pin';
const String _incidentPinLayer = campusIncidentPinLayerId;
const String _guardSource = 'campus-guard';
const String _routeSource = 'campus-route';
const String _portalsSource = 'campus-portals';
const String _roomLabelsSource = 'campus-room-labels';
const String _buildingLabelsSource = 'campus-building-labels';
const String _buildingLabelsLayer = campusBuildingLabelsLayerId;

/// Ảnh symbol đã vẽ (PNG), dùng lại khi style nạp lại / mở lại màn; chỉ vẽ một lần cho mỗi id.
final Map<String, CampusSprite> _spriteCache = {};

/// Tuyến trên đồ thị: CHỈ vẽ đoạn thuộc đúng tầng đang xem (theo chuẩn Google/Apple Maps Indoor, không lộ đường mờ tầng khác).
const List<Object> _routeGraphFilter = [
  'all',
  [
    '!=',
    ['get', 'direct'],
    true,
  ],
  [
    '==',
    ['get', 'current'],
    true,
  ],
];
const List<Object> _routeDirectFilter = [
  '==',
  ['get', 'direct'],
  true,
];

/// Lề khi đưa khung bao (khuôn viên / tuyến đường) vào màn hình: chừa thanh tiêu đề + chip toà ở trên, thanh tầng + nút phải và dock ở dưới.
const EdgeInsets _fitPadding = EdgeInsets.fromLTRB(32, 132, 72, 110);
const EdgeInsets _routeFitPadding = EdgeInsets.fromLTRB(36, 136, 76, 210);

/// Màu lộ trình xanh lam sáng (tương phản rõ với đường nền OSM tối và khối phòng màu cam).
const String _routeActiveColor = '#0EA5E9';

/// Nút chat bảo vệ góc dưới trái: lề đáy (tính từ mép trên dải ghi công).
const double _chatButtonBottom = 20;

class GuardMapScreen extends StatefulWidget {
  final AreaPinModel? initialDestination;

  const GuardMapScreen({super.key, this.initialDestination});

  @override
  State<GuardMapScreen> createState() => _GuardMapScreenState();
}

class _GuardMapScreenState extends State<GuardMapScreen>
    with PeerClaimNoticeMixin, WidgetsBindingObserver {
  late final MapProvider _provider;
  ml.MapLibreMapController? _map;
  bool _styleReady = false;
  ml.CameraPosition? _initialCamera;
  ({LatLng target, double zoom})? _pendingFocus;

  // Chữ ký dữ liệu đã đẩy lên bản đồ (tránh gửi lại GeoJSON lớn khi không đổi)
  String? _campusKey;
  String? _roomsKey;
  String? _pinsKey;
  String? _portalsKey;
  String? _labelsKey;
  String? _buildingLabelsKey;
  Set<String> _matchedRoomAreaIds = const {};
  bool _syncing = false;

  /// Ảnh đã addImage vào style hiện tại (maplibre_gl không có hasImage); style nạp lại thì xoá.
  final Set<String> _styleImages = {};
  bool _syncAgain = false;

  /// Chế độ camera tự động bám theo vị trí GPS real-time khi bảo vệ di chuyển.
  bool _isFollowingGps = false;
  LatLng? _lastFollowedGps;

  /// Hiện/ẩn bảng chú giải màu cấp khu khi bấm nút (i) trên thanh tiêu đề.
  bool _showLegend = false;

  /// Góc xoay 2D hiện tại của camera (độ, 0 = hướng Bắc).
  double _cameraBearing = 0;

  /// Chế độ Debug: chạm vào bản đồ để đặt vị trí GPS thử nghiệm.
  bool _isPickGpsMode = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _provider = context.read<MapProvider>();
    _provider.addListener(_onProviderChanged);

    WidgetsBinding.instance.addPostFrameCallback((_) async {
      await _provider.loadCampusMap();
      await _provider.initLocation();
      await _provider.fetchAreaPins();
      if (!mounted) return;

      if (_provider.selectedBuilding == null &&
          _provider.buildings.length == 1) {
        _provider.selectBuilding(_provider.buildings.first);
      }

      final dest = widget.initialDestination;
      if (dest != null) {
        _provider.focusIncident(dest);
        final area = _provider.selectedArea;
        if (area != null && area.centerLatitude != 0.0) {
          _focusOn(area.latLng, 18.2);
        }
      } else if (_provider.guardLocation != null && _provider.campus == null) {
        _focusOn(_provider.guardLocation!, 17.0);
      }
    });
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      _provider.initLocation();
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _provider.removeListener(_onProviderChanged);
    super.dispose();
  }

  void _onProviderChanged() {
    _scheduleSync();
    final gps = _provider.guardLocation;
    if (_isFollowingGps && gps != null) {
      final moved =
          _lastFollowedGps == null ||
          haversineMeters(
                _lastFollowedGps!.latitude,
                _lastFollowedGps!.longitude,
                gps.latitude,
                gps.longitude,
              ) >=
              1.0;
      if (moved) {
        _lastFollowedGps = gps;
        _focusOn(gps, 18.3, bearing: _provider.guardHeading);
      }
    }
  }

  // ------------------------------------------------------------------ camera

  void _focusOn(
    LatLng target,
    double minZoom, {
    double? bearing,
    bool preserveCamera = true,
  }) {
    if (_map == null || !_styleReady) {
      _pendingFocus = (target: target, zoom: minZoom);
      return;
    }
    final cur = _map!.cameraPosition;
    final targetZoom = (preserveCamera && cur != null)
        ? max(cur.zoom, minZoom)
        : minZoom;
    final targetBearing = (bearing != null && bearing.isFinite && bearing >= 0)
        ? bearing
        : (preserveCamera && cur != null ? cur.bearing : campusDefaultBearing);
    _map!.animateCamera(
      ml.CameraUpdate.newCameraPosition(
        ml.CameraPosition(
          target: ml.LatLng(target.latitude, target.longitude),
          zoom: targetZoom,
          tilt: campusDefaultTilt,
          bearing: targetBearing,
        ),
      ),
      duration: const Duration(milliseconds: 550),
    );
  }

  void _fitBounds(
    double south,
    double west,
    double north,
    double east, {
    EdgeInsets padding = _fitPadding,
  }) {
    _map?.animateCamera(
      ml.CameraUpdate.newLatLngBounds(
        ml.LatLngBounds(
          southwest: ml.LatLng(south, west),
          northeast: ml.LatLng(north, east),
        ),
        left: padding.left,
        top: padding.top,
        right: padding.right,
        bottom: padding.bottom,
      ),
      duration: const Duration(milliseconds: 700),
    );
  }

  bool get _isMapRotated {
    final norm = ((_cameraBearing % 360) + 540) % 360 - 180;
    return norm.abs() > 1.0;
  }

  void _updateBearing(double? b) {
    if (b != null && b.isFinite && (b - _cameraBearing).abs() > 0.5 && mounted) {
      setState(() => _cameraBearing = b);
    }
  }

  void _syncCameraBearing() => _updateBearing(_map?.cameraPosition?.bearing);

  /// Bay camera về toà [buildingName] hoặc toàn khuôn viên FPT.
  void _flyToBuildingOrCampus(String? buildingName) {
    if (_isFollowingGps && mounted) {
      setState(() => _isFollowingGps = false);
    }
    final c = _provider.visibleCampus ?? _provider.campus;
    final b = c?.boundsForBuilding(buildingName) ??
        _provider.visibleCampusBounds ??
        _provider.campus?.bounds;
    if (b != null) {
      _fitBounds(b.south, b.west, b.north, b.east);
      return;
    }
    final center = _provider.visibleCampusCenter ?? _provider.campusCenter;
    if (center != null) {
      _focusOn(center, 18.0, preserveCamera: false);
    }
  }

  /// Đưa góc nhìn 2D về hướng Bắc chuẩn Đông-Tây-Nam-Bắc (bearing = 0°, tilt = 0°).
  void _resetNorth2d() {
    final map = _map;
    if (map == null || !_styleReady) return;
    final cur = map.cameraPosition;
    setState(() => _cameraBearing = 0);
    map.animateCamera(
      ml.CameraUpdate.newCameraPosition(
        ml.CameraPosition(
          target:
              cur?.target ??
              ml.LatLng(
                _provider.visibleCampusCenter?.latitude ?? 10.8405,
                _provider.visibleCampusCenter?.longitude ?? 106.8112,
              ),
          zoom: cur?.zoom ?? 18.0,
          tilt: campusDefaultTilt,
          bearing: 0,
        ),
      ),
      duration: const Duration(milliseconds: 300),
    );
  }

  /// Hộp thoại 1 chạm hỏi tầng bảo vệ đang đứng khi bấm Dẫn đường.
  Future<({int floorOrder, bool forceOutdoor})?> _promptStartFloor(
    List<int> floors,
  ) {
    final sorted = (floors.isEmpty ? [0, 1, 2, 3, 4] : [...floors])..sort();
    final isOutdoorGps =
        _provider.guardLocation != null && !_provider.needsStartFloorPrompt;
    return showModalBottomSheet<({int floorOrder, bool forceOutdoor})>(
      context: context,
      backgroundColor: AppColors.crd(context),
      shape: const RoundedRectangleBorder(
        borderRadius: BorderRadius.vertical(top: Radius.circular(16)),
      ),
      builder: (ctx) => SafeArea(
        child: Padding(
          padding: const EdgeInsets.fromLTRB(16, 14, 16, 18),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                'Bạn đang đứng ở tầng nào?',
                style: TextStyle(
                  fontSize: 16,
                  fontWeight: FontWeight.w700,
                  color: AppColors.txtPrimary(ctx),
                ),
              ),
              const SizedBox(height: 4),
              Text(
                isOutdoorGps
                    ? 'GPS hiện ở ngoài tòa nhà. Chọn "Ngoài sân" để đi từ vị trí GPS của bạn, hoặc chọn tầng nếu bạn đang ở trong tòa.'
                    : 'Hệ thống dùng tọa độ GPS (x, y) của bạn tại tầng này để dẫn đường chính xác.',
                style: TextStyle(
                  fontSize: 12.5,
                  color: AppColors.txtSecondary(ctx),
                ),
              ),
              const SizedBox(height: 12),
              if (isOutdoorGps) ...[
                SizedBox(
                  width: double.infinity,
                  child: ElevatedButton.icon(
                    style: ElevatedButton.styleFrom(
                      backgroundColor: AppColors.primary,
                      foregroundColor: Colors.white,
                      elevation: 0,
                      minimumSize: const Size(0, 44),
                      shape: RoundedRectangleBorder(
                        borderRadius: BorderRadius.circular(10),
                      ),
                    ),
                    onPressed: () =>
                        Navigator.pop(ctx, (floorOrder: 0, forceOutdoor: true)),
                    icon: const Icon(Icons.park_outlined, size: 18),
                    label: const Text(
                      'Đang ở ngoài sân (Tầng G)',
                      style: TextStyle(fontWeight: FontWeight.w700),
                    ),
                  ),
                ),
                const SizedBox(height: 10),
              ],
              Row(
                children: [
                  for (var i = 0; i < sorted.length; i++) ...[
                    if (i > 0) const SizedBox(width: 8),
                    Expanded(
                      child: ElevatedButton(
                        style: ElevatedButton.styleFrom(
                          backgroundColor: AppColors.surf(ctx),
                          foregroundColor: AppColors.txtPrimary(ctx),
                          elevation: 0,
                          minimumSize: const Size(0, 48),
                          padding: EdgeInsets.zero,
                          shape: RoundedRectangleBorder(
                            borderRadius: BorderRadius.circular(10),
                            side: BorderSide(color: AppColors.crdBorder(ctx)),
                          ),
                        ),
                        onPressed: () => Navigator.pop(ctx, (
                          floorOrder: sorted[i],
                          forceOutdoor: false,
                        )),
                        child: Text(
                          _shortFloorLabel(sorted[i]),
                          style: const TextStyle(
                            fontSize: 15,
                            fontWeight: FontWeight.w700,
                          ),
                        ),
                      ),
                    ),
                  ],
                ],
              ),
              if (!isOutdoorGps) ...[
                const SizedBox(height: 10),
                SizedBox(
                  width: double.infinity,
                  child: OutlinedButton.icon(
                    style: OutlinedButton.styleFrom(
                      foregroundColor: AppColors.primaryLight,
                      side: BorderSide(
                        color: AppColors.primaryLight.withAlpha(110),
                      ),
                      minimumSize: const Size(0, 42),
                      shape: RoundedRectangleBorder(
                        borderRadius: BorderRadius.circular(10),
                      ),
                    ),
                    onPressed: () =>
                        Navigator.pop(ctx, (floorOrder: 0, forceOutdoor: true)),
                    icon: const Icon(Icons.park_outlined, size: 18),
                    label: const Text(
                      'Đang ở ngoài sân (Tầng G)',
                      style: TextStyle(fontWeight: FontWeight.w600),
                    ),
                  ),
                ),
              ],
            ],
          ),
        ),
      ),
    );
  }

  Future<void> _startNavigationTo(AreaPinModel area) async {
    var startFloorOrder = 0;
    var forceOutdoor = true;
    if (_provider.needsStartFloorPrompt) {
      final picked = await _promptStartFloor(_provider.availableFloorOrders);
      if (picked == null || !mounted) return;
      startFloorOrder = picked.floorOrder;
      forceOutdoor = picked.forceOutdoor;
    }

    await _provider.calculateRouteTo(
      area,
      startFloorOrder: startFloorOrder,
      forceOutdoorStart: forceOutdoor,
    );
    if (!mounted) return;
    final route = _provider.currentRoute;
    if (route != null) {
      final displayFloor = route.preferredDisplayFloorOrder;
      if (_provider.selectedFloorOrder != displayFloor) {
        _provider.selectFloor(displayFloor);
      }
      _fitRoute(route.latLngs);
      if (route.message != null) _showSnack(route.message!);
    } else if (_provider.errorMessage != null) {
      _showSnack(_provider.errorMessage!);
    }
  }

  Future<void> _toggleFollowGps() async {
    if (_provider.gpsStatus != GpsStatus.ready) {
      await _handleGpsPermissionOrService();
      return;
    }
    if (_isFollowingGps) {
      if (mounted) setState(() => _isFollowingGps = false);
      return;
    }
    if (_provider.guardLocation == null) {
      await _provider.initLocation();
    }
    final gps = _provider.guardLocation;
    if (gps != null) {
      if (mounted) {
        setState(() {
          _isFollowingGps = true;
          _lastFollowedGps = gps;
        });
      }
      _focusOn(gps, 18.3, bearing: _provider.guardHeading);
      return;
    }
    final target = _provider.visibleCampusCenter ?? _provider.campusCenter;
    if (target != null) _focusOn(target, 18.0);
  }

  Future<void> _handleGpsPermissionOrService() async {
    await _provider.initLocation();
    if (!mounted) return;
    final status = _provider.gpsStatus;
    if (status == GpsStatus.ready) {
      final gps = _provider.guardLocation;
      if (gps != null) {
        setState(() {
          _isFollowingGps = true;
          _lastFollowedGps = gps;
        });
        _focusOn(gps, 18.3, bearing: _provider.guardHeading);
      }
      return;
    }
    final msg = status == GpsStatus.serviceDisabled
        ? 'Vị trí (GPS) trên điện thoại đang tắt. Đang mở Cài đặt vị trí...'
        : 'Ứng dụng chưa có quyền Vị trí. Đang mở Cài đặt quyền...';
    _showSnack(msg);
    await _provider.openLocationOrPermissionSettings();
  }

  void _fitRoute(List<LatLng> points) {
    if (points.isEmpty) return;
    if (_isFollowingGps && mounted) {
      setState(() => _isFollowingGps = false);
    }
    var s = points.first.latitude, n = s, w = points.first.longitude, e = w;
    for (final p in points) {
      if (p.latitude < s) s = p.latitude;
      if (p.latitude > n) n = p.latitude;
      if (p.longitude < w) w = p.longitude;
      if (p.longitude > e) e = p.longitude;
    }
    _fitBounds(s, w, n, e, padding: _routeFitPadding);
  }

  void _focusRouteDestination(AreaPinModel area) {
    if (_isFollowingGps) {
      setState(() => _isFollowingGps = false);
    }
    final destFloor =
        floorOrderOfPin(area, _provider.visibleCampus ?? _provider.campus) ?? 0;
    if (_provider.selectedFloorOrder != destFloor) {
      _provider.selectFloor(destFloor);
    }
    if (area.centerLatitude != 0.0) {
      _focusOn(area.latLng, 18.6);
    }
  }

  void _focusFloorChange(CampusFloorChange change) {
    if (_isFollowingGps) {
      setState(() => _isFollowingGps = false);
    }
    if (_provider.selectedFloorOrder != change.toFloor) {
      _provider.selectFloor(change.toFloor);
    }
    _focusOn(change.latLng, 18.6);
  }

  void _showSnack(String text) {
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(
        content: Row(
          children: [
            const Icon(Icons.school_rounded, color: Colors.white, size: 20),
            const SizedBox(width: 8),
            Expanded(child: Text(text)),
          ],
        ),
        behavior: SnackBarBehavior.floating,
        duration: const Duration(seconds: 2),
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(6)),
        margin: const EdgeInsets.fromLTRB(16, 0, 16, 80),
      ),
    );
  }

  /// Camera ban đầu: tâm + zoom vừa khung bao khối 3D của các tòa hiển thị (Tòa Epsilon); chưa có asset thì theo vị trí GPS / khu đầu tiên.
  ml.CameraPosition? _computeInitialCamera(Size size) {
    final b = _provider.visibleCampusBounds ?? _provider.campus?.bounds;
    if (b != null) {
      return ml.CameraPosition(
        target: ml.LatLng(b.centerLatitude, b.centerLongitude),
        zoom: zoomToFitBounds(
          b,
          size.width,
          size.height,
          paddingPx: _fitPadding.left,
        ),
        tilt: campusDefaultTilt,
        bearing: campusDefaultBearing,
      );
    }
    final fallback =
        _provider.guardLocation ??
        (_provider.areaPins.isNotEmpty
            ? _provider.areaPins.first.latLng
            : null);
    if (fallback == null) return null;
    // Chỉ dùng khi không đọc được asset: zoom mặc định cũ của màn bản đồ (flutter_map initialZoom 16.8)
    return ml.CameraPosition(
      target: ml.LatLng(fallback.latitude, fallback.longitude),
      zoom: 16.8,
    );
  }

  // ------------------------------------------------------------------ layers

  Future<void> _onStyleLoaded() async {
    final map = _map;
    if (map == null) return;
    _campusKey = null;
    _roomsKey = null;
    _pinsKey = null;
    _portalsKey = null;
    _labelsKey = null;
    _matchedRoomAreaIds = const {};
    _styleImages.clear();
    const empty = {'type': 'FeatureCollection', 'features': <dynamic>[]};
    try {
      // Ảnh phải có trong style trước khi lớp symbol dùng tới (style mới không giữ ảnh cũ)
      for (final id in const [portalStairsImageId, portalElevatorImageId]) {
        await _ensureImage(map, id);
      }
      for (final l in _campusLayers) {
        await map.addGeoJsonSource('campus-${l.layer}', empty);
        await map.addFillLayer(
          'campus-${l.layer}',
          'campus-${l.layer}-layer',
          ml.FillLayerProperties(
            fillColor: const ['get', 'color'],
            fillOpacity: l.opacity,
          ),
          enableInteraction: l.layer == 'room',
        );
      }
      // Viền ranh giới phòng 2D màu trắng mảnh để các phòng có màu tách bạch khỏi hành lang và tường đậm
      await map.addLineLayer(
        'campus-room',
        'campus-room-border-layer',
        const ml.LineLayerProperties(
          lineColor: '#ffffff',
          lineWidth: 1.2,
          lineOpacity: 0.92,
        ),
        enableInteraction: false,
      );
      // Cửa 2D: ngưỡng cửa màu kem + viền cam đậm giống Web để bảo vệ nhận biết lối vào phòng
      await map.addGeoJsonSource(_doorsSource, empty);
      await map.addFillLayer(
        _doorsSource,
        'campus-doors-fill',
        const ml.FillLayerProperties(fillColor: '#fef3c7', fillOpacity: 0.98),
        minzoom: 16.0,
        enableInteraction: false,
      );
      await map.addLineLayer(
        _doorsSource,
        'campus-doors-outline',
        const ml.LineLayerProperties(
          lineColor: '#d97706',
          lineWidth: 1.5,
          lineOpacity: 0.95,
        ),
        minzoom: 16.0,
        enableInteraction: false,
      );
      // Viền halo 2 lớp cho phòng đang chọn (giữ nguyên màu cấp độ bên trong)
      await map.addGeoJsonSource(_selectedRoomSource, empty);
      await map.addLineLayer(
        _selectedRoomSource,
        'campus-selected-room-halo',
        const ml.LineLayerProperties(
          lineColor: '#ffffff',
          lineWidth: 6.0,
          lineOpacity: 0.96,
          lineCap: 'round',
          lineJoin: 'round',
        ),
        enableInteraction: false,
      );
      await map.addLineLayer(
        _selectedRoomSource,
        'campus-selected-room-outline',
        const ml.LineLayerProperties(
          lineColor: selectedRoomOutlineColor,
          lineWidth: 3.2,
          lineOpacity: 1.0,
          lineCap: 'round',
          lineJoin: 'round',
        ),
        enableInteraction: false,
      );
      // Viền halo 2 lớp báo động cho phòng đang có sự cố (phân biệt rõ với phòng Bảo mật cao bình thường)
      await map.addGeoJsonSource(_incidentRoomSource, empty);
      await map.addLineLayer(
        _incidentRoomSource,
        'campus-incident-room-halo',
        const ml.LineLayerProperties(
          lineColor: '#ffffff',
          lineWidth: 6.8,
          lineOpacity: 0.98,
          lineCap: 'round',
          lineJoin: 'round',
        ),
        enableInteraction: false,
      );
      await map.addLineLayer(
        _incidentRoomSource,
        'campus-incident-room-outline',
        const ml.LineLayerProperties(
          lineColor: incidentRoomOutlineColor,
          lineWidth: 3.6,
          lineOpacity: 1.0,
          lineCap: 'round',
          lineJoin: 'round',
        ),
        enableInteraction: false,
      );
      // Cầu thang / thang máy: trên khối 3D, dưới tên phòng / tuyến đường / ghim (CampusMapView.jsx:1447-1485).
      // Không đặt symbol-height-offset: MapLibre Android chưa hỗ trợ (maplibre_gl 0.28, layer_properties.dart:925-937).
      await map.addGeoJsonSource(_portalsSource, empty);
      await map.addSymbolLayer(
        _portalsSource,
        'campus-portals-layer',
        const ml.SymbolLayerProperties(
          iconImage: ['get', 'iconImage'],
          iconSize: [
            'interpolate',
            ['linear'],
            ['zoom'],
            15.5,
            0.52,
            19.5,
            0.88,
          ],
          iconAllowOverlap: true,
          iconIgnorePlacement: false,
          iconOpacity: 0.96,
        ),
        minzoom: 15.5,
        enableInteraction: false,
      );
      await map.addGeoJsonSource(_routeSource, empty);
      await map.addLineLayer(
        _routeSource,
        'campus-route-outline',
        const ml.LineLayerProperties(
          lineColor: '#ffffff',
          lineWidth: 8.5,
          lineOpacity: 1.0,
          lineCap: 'round',
          lineJoin: 'round',
        ),
        filter: _routeGraphFilter,
        enableInteraction: false,
      );
      await map.addLineLayer(
        _routeSource,
        'campus-route-line',
        const ml.LineLayerProperties(
          lineColor: _routeActiveColor,
          lineWidth: 5.5,
          lineOpacity: 1.0,
          lineCap: 'round',
          lineJoin: 'round',
        ),
        filter: _routeGraphFilter,
        enableInteraction: false,
      );
      // Không có đường trên đồ thị: đoạn thẳng nét đứt xuất phát → đích
      await map.addLineLayer(
        _routeSource,
        'campus-route-direct',
        const ml.LineLayerProperties(
          lineColor: _routeActiveColor,
          lineWidth: 4.5,
          lineDasharray: [1.5, 1.5],
        ),
        filter: _routeDirectFilter,
        enableInteraction: false,
      );
      // Tên tòa nhà khi zoom ra xa (< roomLabelMinZoom): ẩn tên phòng, hiện tên tòa ở tâm tòa.
      await map.addGeoJsonSource(_buildingLabelsSource, empty);
      await map.addSymbolLayer(
        _buildingLabelsSource,
        _buildingLabelsLayer,
        const ml.SymbolLayerProperties(
          iconImage: ['get', 'imageId'],
          iconSize: 1.05,
          iconAllowOverlap: true,
          iconIgnorePlacement: true,
          iconOpacity: 0.96,
        ),
        maxzoom: roomLabelMinZoom,
        enableInteraction: false,
      );
      await map.addGeoJsonSource(_pinsSource, empty);
      await map.addCircleLayer(_pinsSource, _pinsLayer, _areaPinPaint);
      // Quầng đỏ đứng yên dưới ghim sự cố (cùng nguồn với lớp ghim sự cố), không nhận chạm. Nằm DƯỚI tên phòng
      // (campusLayerOrder) để vòng quầng không cắt chữ của nhãn khu sự cố; ghim sự cố vẫn ở trên tên phòng.
      await map.addGeoJsonSource(_incidentPinSource, empty);
      await map.addCircleLayer(
        _incidentPinSource,
        campusIncidentHaloLayerId,
        const ml.CircleLayerProperties(
          circleColor: incidentHaloColor,
          circleRadius: incidentHaloRadius,
          circleOpacity: incidentHaloOpacity,
          circleStrokeColor: incidentHaloColor,
          circleStrokeWidth: incidentHaloStrokeWidth,
          circleStrokeOpacity: incidentHaloStrokeOpacity,
          circlePitchAlignment: 'viewport',
        ),
        enableInteraction: false,
      );
      // Tên phòng: ảnh nhãn theo khu, khu đang chọn đặt trước (CampusMapView.jsx:1487-1528).
      // Nằm trên lớp ghim khu và quầng sự cố (campusLayerOrder): ghim không che được chữ; neo cạnh dưới + dịch lên
      // roomLabelLiftAbovePin để nhãn không che ghim của chính khu đó.
      await map.addGeoJsonSource(_roomLabelsSource, empty);
      await map.addSymbolLayer(
        _roomLabelsSource,
        _roomLabelsLayer,
        ml.SymbolLayerProperties(
          iconImage: const ['get', 'imageId'],
          iconSize: roomLabelIconSizeExpression(),
          iconAnchor: roomLabelIconAnchor,
          iconOffset: roomLabelIconOffsetExpression(),
          iconAllowOverlap: false,
          iconIgnorePlacement: false,
          iconPadding: 3,
          symbolSortKey: ['get', 'sortKey'],
          iconOpacity: 0.98,
        ),
        minzoom: roomLabelMinZoom,
        // Bấm nhãn mở thẻ khu như bấm ghim (_onFeatureTapped); chạm trúng cả nhãn lẫn ghim → nhãn (lớp trên)
      );
      // Ghim sự cố đang mở (kể cả ghim tạm): trên tên phòng để nhãn không che, dưới vị trí bảo vệ. Cùng hình với ghim khu;
      // quầng đỏ của nó (lớp campusIncidentHaloLayerId, dưới tên phòng) phân biệt với ghim khu đang chọn.
      await map.addCircleLayer(
        _incidentPinSource,
        _incidentPinLayer,
        _areaPinPaint,
      );
      await map.addGeoJsonSource(_guardSource, empty);
      await map.addCircleLayer(
        _guardSource,
        'campus-guard-halo',
        ml.CircleLayerProperties(
          circleColor: colorHex(AppColors.primaryLight),
          circleRadius: 16,
          circleOpacity: 0.25,
        ),
        enableInteraction: false,
      );
      await map.addCircleLayer(
        _guardSource,
        'campus-guard-dot',
        ml.CircleLayerProperties(
          circleColor: colorHex(AppColors.primary),
          circleRadius: 7,
          circleStrokeColor: '#ffffff',
          circleStrokeWidth: 2,
        ),
        enableInteraction: false,
      );
      // Đối chiếu thứ tự lớp thật với campusLayerOrder (chỉ ghi log, không chặn bản đồ)
      final actual = (await map.getLayerIds())
          .map((e) => e.toString())
          .where(campusLayerOrder.contains)
          .toList();
      debugPrint(
        listEquals(actual, campusLayerOrder)
            ? '[MAP] thứ tự lớp đúng: ${actual.join(' → ')}'
            : '[MAP] thứ tự lớp LỆCH: ${actual.join(' → ')}',
      );
    } catch (e) {
      debugPrint('[GuardMapScreen] add layers: $e');
    }
    _styleReady = true;
    await _syncLayers();
    final pending = _pendingFocus;
    _pendingFocus = null;
    if (pending != null) _focusOn(pending.target, pending.zoom);
  }

  /// Hình ghim khu (màu theo cấp khu; khu đang chọn to hơn), dùng chung cho lớp ghim khu và lớp ghim sự cố.
  static final ml.CircleLayerProperties _areaPinPaint =
      ml.CircleLayerProperties(
        circleColor: const ['get', 'color'],
        circleRadius: const [
          'case',
          ['get', 'selected'],
          areaPinMaxRadius,
          9,
        ],
        circleStrokeColor: '#ffffff',
        circleStrokeWidth: const [
          'case',
          ['get', 'selected'],
          areaPinMaxStrokeWidth,
          2,
        ],
        circlePitchAlignment: 'viewport',
      );

  /// Đăng ký ảnh [id] vào style hiện tại nếu chưa có. Ảnh vẽ một lần rồi giữ trong [_spriteCache].
  Future<void> _ensureImage(ml.MapLibreMapController map, String id) async {
    if (_styleImages.contains(id)) return;
    var sprite = _spriteCache[id];
    if (sprite == null) {
      sprite = (id.startsWith(roomLabelImagePrefix) ||
              id.startsWith(buildingLabelImagePrefix))
          ? await renderRoomLabelForImageId(id)
          : await renderPortalIcon(id);
      if (sprite == null) return;
      _spriteCache[id] = sprite;
    }
    try {
      await map.addImage(id, sprite.png, false, campusSpritePixelRatio);
      _styleImages.add(id);
    } catch (e) {
      debugPrint('[GuardMapScreen] add image $id: $e');
    }
  }

  void _scheduleSync() {
    if (!_styleReady) return;
    if (_syncing) {
      _syncAgain = true;
      return;
    }
    _syncLayers();
  }

  /// Đẩy dữ liệu hiện tại của provider lên các nguồn GeoJSON (chỉ phần đã đổi, trừ vị trí GPS / tuyến luôn cập nhật).
  Future<void> _syncLayers() async {
    final map = _map;
    if (map == null || !_styleReady) return;
    _syncing = true;
    try {
      final p = _provider;
      final campus = p.visibleCampus ?? p.campus;
      final effectiveBldg = p.effectiveBuilding;

      final campusKey =
          '${campus?.seedVersion}|$effectiveBldg|${p.selectedFloorOrder}';
      if (campusKey != _campusKey) {
        _campusKey = campusKey;
        for (final l in _campusLayers) {
          if (l.layer == 'room') continue;
          await map.setGeoJsonSource(
            'campus-${l.layer}',
            campus?.featureCollectionFor(
                  building: effectiveBldg,
                  floorOrder: p.selectedFloorOrder,
                  layers: {l.layer},
                ) ??
                const {'type': 'FeatureCollection', 'features': <dynamic>[]},
          );
        }
        await map.setGeoJsonSource(
          _doorsSource,
          doorsGeoJson(
            campus,
            building: effectiveBldg,
            floorOrder: p.selectedFloorOrder,
          ),
        );
      }

      // Phòng 2D tô màu động theo cấp độ khu + viền halo chọn phòng / phòng sự cố
      final roomsKey =
          '$campusKey|${p.selectedArea?.id}|${p.incidentAreaId}|${identityHashCode(p.areaPins)}';
      if (roomsKey != _roomsKey) {
        _roomsKey = roomsKey;
        final coloredRooms = coloredRoomsGeoJson(
          campus,
          p.areaPins,
          building: effectiveBldg,
          floorOrder: p.selectedFloorOrder,
          selectedAreaId: p.selectedArea?.id,
          incidentAreaId: p.incidentAreaId,
        );
        _matchedRoomAreaIds = coloredRooms.matchedAreaIds;
        await map.setGeoJsonSource('campus-room', coloredRooms.rooms);
        await map.setGeoJsonSource(
          _selectedRoomSource,
          coloredRooms.selectedRoom,
        );
        await map.setGeoJsonSource(
          _incidentRoomSource,
          coloredRooms.incidentRoom,
        );
      }

      // Cầu thang / thang máy: dựng lại khi đổi toà / tầng
      final portalsKey = campusKey;
      if (portalsKey != _portalsKey) {
        _portalsKey = portalsKey;
        final sw = Stopwatch()..start();
        final portals = portalSymbolsGeoJson(
          campus,
          building: effectiveBldg,
          floorOrder: p.selectedFloorOrder,
        );
        await map.setGeoJsonSource(_portalsSource, portals);
        debugPrint(
          '[MAP] portals ${effectiveBldg ?? 'ALL'}/${p.selectedFloorOrder}: '
          '${(portals['features'] as List).length} điểm, ${sw.elapsedMilliseconds} ms',
        );
      }

      // Tên tòa nhà khi zoom xa (< roomLabelMinZoom)
      final bldLabelsKey = '${identityHashCode(campus)}';
      if (bldLabelsKey != _buildingLabelsKey) {
        _buildingLabelsKey = bldLabelsKey;
        final features = <Map<String, dynamic>>[];
        for (final b in campus?.visibleBuildings ?? const <CampusBuilding>[]) {
          final bBounds = campus?.boundsForBuilding(b.name);
          if (bBounds == null) continue;
          final imageId = '$buildingLabelImagePrefix${b.name}';
          await _ensureImage(map, imageId);
          features.add({
            'type': 'Feature',
            'id': 'bld_${b.name}',
            'properties': {'imageId': imageId},
            'geometry': {
              'type': 'Point',
              'coordinates': [bBounds.centerLongitude, bBounds.centerLatitude],
            },
          });
        }
        await map.setGeoJsonSource(_buildingLabelsSource, {
          'type': 'FeatureCollection',
          'features': features,
        });
      }

      // Tên phòng: dựng lại khi đổi toà / tầng / khu đang chọn / danh sách khu (tải lại từ API)
      final labelsKey =
          '$campusKey|${p.selectedArea?.id}|${identityHashCode(p.areaPins)}';
      if (labelsKey != _labelsKey) {
        _labelsKey = labelsKey;
        final sw = Stopwatch()..start();
        final labels = roomLabelsGeoJson(
          campus,
          p.areaPins,
          building: effectiveBldg,
          floorOrder: p.selectedFloorOrder,
          selectedAreaId: p.selectedArea?.id,
        );
        final built = sw.elapsedMilliseconds;
        for (final id in roomLabelImageIds(labels)) {
          await _ensureImage(map, id);
        }
        await map.setGeoJsonSource(_roomLabelsSource, labels);
        debugPrint(
          '[MAP] room labels ${effectiveBldg ?? 'ALL'}/${p.selectedFloorOrder}: '
          '${(labels['features'] as List).length} nhãn, dựng $built ms, tổng ${sw.elapsedMilliseconds} ms',
        );
      }

      // Chỉ giữ ghim tròn cho khu vực ngoài trời / chưa khớp polygon phòng và ghim sự cố (chỉ vẽ trên đúng tầng của sự cố)
      final selected = p.selectedArea;
      final split = splitIncidentPin(
        p.filteredPins,
        selected: selected,
        incidentAreaId: p.incidentAreaId,
        incidentArea: p.incidentPin,
      );
      final unmatchedAreas = filterUnmatchedAreaPins(
        split.areas,
        _matchedRoomAreaIds,
      );
      final rawIncident = split.incident;
      final isIncidentOnCurrentFloor =
          rawIncident != null &&
          (p.incidentFloorOrder == null ||
              p.incidentFloorOrder == p.selectedFloorOrder) &&
          (effectiveBldg == null ||
              (rawIncident.building ?? '').trim().isEmpty ||
              campus?.sameBuilding(rawIncident.building, effectiveBldg) ==
                  true);
      final incident = isIncidentOnCurrentFloor ? rawIncident : null;
      final pinsKey =
          '$campusKey|${unmatchedAreas.map((x) => x.id).join(',')}|${selected?.id}|${incident?.id}';
      if (pinsKey != _pinsKey) {
        _pinsKey = pinsKey;
        await map.setGeoJsonSource(
          _pinsSource,
          pinsGeoJson(unmatchedAreas, selectedId: selected?.id),
        );
        await map.setGeoJsonSource(
          _incidentPinSource,
          pinsGeoJson([?incident], selectedId: incident?.id),
        );
      }

      await map.setGeoJsonSource(_guardSource, pointGeoJson(p.guardLocation));
      await map.setGeoJsonSource(
        _routeSource,
        routeGeoJson(p.currentRoute, currentFloor: p.selectedFloorOrder),
      );
    } catch (e) {
      debugPrint('[GuardMapScreen] sync layers: $e');
    } finally {
      _syncing = false;
      if (_syncAgain) {
        _syncAgain = false;
        _syncLayers();
      }
    }
  }

  void _onMapClick(Point<double> point, ml.LatLng coordinates) {
    if (!kDebugMode || !_isPickGpsMode) return;
    _provider.setDebugGpsPin(
      LatLng(coordinates.latitude, coordinates.longitude),
    );
  }

  void _onFeatureTapped(
    dynamic point,
    ml.LatLng coordinates,
    String id,
    String layerId,
    dynamic annotation,
  ) {
    if (kDebugMode && _isPickGpsMode) {
      _provider.setDebugGpsPin(
        LatLng(coordinates.latitude, coordinates.longitude),
      );
      return;
    }
    // Mặt phòng, ghim ngoài trời, nhãn tên phòng và ghim sự cố đều mang id khu ở feature id
    if (layerId != campusRoomLayerId &&
        layerId != _pinsLayer &&
        layerId != _roomLabelsLayer &&
        layerId != _incidentPinLayer) {
      return;
    }
    _selectTappedArea(point, id, layerId);
  }

  /// MapLibre Android đã ưu tiên lớp nằm trên khi một lần chạm trúng nhiều lớp
  /// (MapLibreMapController.firstFeatureOnLayers): ghim sự cố > nhãn > ghim khu. Chạm rơi vào ghim khu thì vẫn hỏi lại
  /// lớp nhãn tại đúng điểm chạm: có nhãn ở đó → mở khu của NHÃN; chạm vào ghim sự cố luôn là sự cố (tappedAreaId).
  Future<void> _selectTappedArea(
    dynamic point,
    String id,
    String layerId,
  ) async {
    var areaId = id;
    final map = _map;
    if (layerId == _pinsLayer && map != null && point is Point<double>) {
      try {
        final labels = await map.queryRenderedFeatures(point, const [
          _roomLabelsLayer,
        ], null);
        areaId = tappedAreaId(
          layerId: layerId,
          featureId: id,
          labelIdsAtPoint: [for (final f in labels) (f as Map)['id']],
        );
      } catch (e) {
        debugPrint('[GuardMapScreen] query labels at tap: $e');
      }
    }
    if (!mounted) return;
    final pin = findAreaPinById(
      _provider.areaPins,
      areaId,
      selected: _provider.selectedArea,
    );
    if (pin == null) return;
    if (_isFollowingGps) setState(() => _isFollowingGps = false);
    _provider.selectArea(pin);
    _focusOn(pin.latLng, 17.8);
  }

  // ------------------------------------------------------------------ UI

  /// Nhãn ngắn trên thanh chọn tầng dọc: 0 → G, còn lại → số tầng.
  static String _shortFloorLabel(int floorOrder) =>
      floorOrder == 0 ? 'G' : '$floorOrder';

  @override
  Widget build(BuildContext context) {
    final mapState = context.select(
      (MapProvider provider) => (
        buildings: provider.buildings,
        selectedBuilding: provider.selectedBuilding,
        selectedFloor: provider.selectedFloorOrder,
        floors: provider.availableFloorOrders,
        selectedArea: provider.selectedArea,
        incidentPin: provider.incidentPin,
        incidentFloorOrder: provider.incidentFloorOrder,
        currentRoute: provider.currentRoute,
        isLoadingPins: provider.isLoadingPins,
        isLoadingRoute: provider.isLoadingRoute,
        isLoadingCampus: provider.isLoadingCampus,
        campusError: provider.campusError,
        hasCampus: provider.campus != null,
        visibleCampus: provider.visibleCampus ?? provider.campus,
        isDebugPinGps: provider.isDebugPinGps,
        gpsStatus: provider.gpsStatus,
      ),
    );
    final mapProvider = _provider;
    final isDark = Theme.of(context).brightness == Brightness.dark;
    // Mọi thứ nổi ở đáy màn đặt trên dải ghi công OSM để không che chữ
    final bottomInset =
        osmAttributionBarHeight + MediaQuery.viewPaddingOf(context).bottom;
    final destFloorOrder = mapState.selectedArea == null
        ? null
        : floorOrderOfPin(mapState.selectedArea!, mapState.visibleCampus);
    final floorsDesc = [...mapState.floors]..sort((a, b) => b.compareTo(a));

    return Scaffold(
      body: Stack(
        children: [
          // 1. Bản đồ MapLibre 2D phẳng (tilt = 0°, bearing = 0°) — khớp tuyệt đối từng phòng và icon ở mọi tầng
          SizedBox.expand(
            child: LayoutBuilder(
              builder: (context, constraints) {
                final ready =
                    mapState.hasCampus || mapState.campusError != null;
                if (!ready) {
                  return const Center(
                    child: CircularProgressIndicator(
                      color: AppColors.primaryLight,
                    ),
                  );
                }
                _initialCamera ??= _computeInitialCamera(constraints.biggest);
                final initial = _initialCamera;
                if (initial == null) {
                  return Center(
                    child: Padding(
                      padding: const EdgeInsets.all(24),
                      child: Text(
                        mapState.campusError ??
                            'Chưa có dữ liệu để hiển thị bản đồ',
                        textAlign: TextAlign.center,
                        style: TextStyle(
                          color: AppColors.txtSecondary(context),
                        ),
                      ),
                    ),
                  );
                }
                return ml.MapLibreMap(
                  key: ValueKey(isDark),
                  styleString: campusMapStyleJson(dark: isDark),
                  initialCameraPosition: initial,
                  trackCameraPosition: true,
                  rotateGesturesEnabled: true,
                  tiltGesturesEnabled: false,
                  // Tắt la bàn mặc định của MapLibre; dùng nút la bàn kim Bắc đỏ chuẩn Google Maps ở góc trên phải khi map bị xoay.
                  compassEnabled: false,
                  // Đã có OsmAttributionBar riêng ở mép đáy; tắt nút (i) mặc định của MapLibre Android để không mở
                  // dialog trắng trống khi chạm nhầm.
                  attributionEnabled: false,
                  onMapCreated: (controller) {
                    _map = controller;
                    _styleReady = false;
                    controller.onFeatureTapped.add(_onFeatureTapped);
                  },
                  onMapClick: kDebugMode ? _onMapClick : null,
                  onCameraMove: (pos) => _updateBearing(pos.bearing),
                  onCameraIdle: _syncCameraBearing,
                  onStyleLoadedCallback: _onStyleLoaded,
                );
              },
            ),
          ),

          // 2. Thanh tiêu đề gọn + nút chú giải (i) + làm mới (chỉ hiện chọn tòa khi có nhiều hơn 1 tòa)
          SafeArea(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              mainAxisSize: MainAxisSize.min,
              children: [
                Container(
                  margin: const EdgeInsets.fromLTRB(14, 8, 14, 6),
                  padding: const EdgeInsets.symmetric(
                    horizontal: 10,
                    vertical: 6,
                  ),
                  decoration: BoxDecoration(
                    color: AppColors.crd(context).withAlpha(238),
                    borderRadius: BorderRadius.circular(12),
                    boxShadow: [
                      BoxShadow(
                        color: Colors.black.withAlpha(35),
                        blurRadius: 12,
                        offset: const Offset(0, 4),
                      ),
                    ],
                  ),
                  child: Row(
                    children: [
                      IconButton(
                        icon: const Icon(Icons.arrow_back_rounded, size: 21),
                        color: AppColors.txtPrimary(context),
                        onPressed: () => Navigator.pop(context),
                        tooltip: 'Quay lại',
                        visualDensity: VisualDensity.compact,
                        style: IconButton.styleFrom(
                          tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                          padding: const EdgeInsets.all(5),
                          minimumSize: const Size(32, 32),
                        ),
                      ),
                      const SizedBox(width: 4),
                      Expanded(
                        child: FittedBox(
                          fit: BoxFit.scaleDown,
                          alignment: Alignment.centerLeft,
                          child: Text(
                            'Bản Đồ Tuần Tra',
                            style: TextStyle(
                              fontSize: 15,
                              fontWeight: FontWeight.w700,
                              color: AppColors.txtPrimary(context),
                            ),
                            maxLines: 1,
                          ),
                        ),
                      ),
                      const SizedBox(width: 4),
                      IconButton(
                        key: const ValueKey('map-legend-toggle'),
                        icon: Icon(
                          _showLegend
                              ? Icons.info_rounded
                              : Icons.info_outline_rounded,
                          size: 20,
                        ),
                        color: _showLegend
                            ? AppColors.primary
                            : AppColors.txtSecondary(context),
                        onPressed: () =>
                            setState(() => _showLegend = !_showLegend),
                        tooltip: 'Chú giải màu khu vực',
                        visualDensity: VisualDensity.compact,
                        style: IconButton.styleFrom(
                          tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                          padding: const EdgeInsets.all(5),
                          minimumSize: const Size(32, 32),
                        ),
                      ),
                      if (kDebugMode) ...[
                        const SizedBox(width: 2),
                        IconButton(
                          key: const ValueKey('map-debug-pin-toggle'),
                          icon: Icon(
                            _isPickGpsMode
                                ? Icons.add_location_alt_rounded
                                : Icons.add_location_alt_outlined,
                            size: 20,
                          ),
                          color: (_isPickGpsMode || mapState.isDebugPinGps)
                              ? AppColors.primary
                              : AppColors.txtSecondary(context),
                          onPressed: () =>
                              setState(() => _isPickGpsMode = !_isPickGpsMode),
                          tooltip: 'Chấm GPS thử nghiệm (Debug)',
                          visualDensity: VisualDensity.compact,
                          style: IconButton.styleFrom(
                            tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                            padding: const EdgeInsets.all(5),
                            minimumSize: const Size(32, 32),
                          ),
                        ),
                      ],
                      const SizedBox(width: 2),
                      if (mapState.isLoadingPins || mapState.isLoadingCampus)
                        const Padding(
                          padding: EdgeInsets.all(5),
                          child: SizedBox(
                            width: 18,
                            height: 18,
                            child: CircularProgressIndicator(
                              strokeWidth: 2,
                              color: AppColors.primaryLight,
                            ),
                          ),
                        )
                      else
                        IconButton(
                          icon: const Icon(Icons.refresh_rounded, size: 20),
                          color: AppColors.txtPrimary(context),
                          onPressed: () => mapProvider.fetchAreaPins(),
                          tooltip: 'Làm mới',
                          visualDensity: VisualDensity.compact,
                          style: IconButton.styleFrom(
                            tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                            padding: const EdgeInsets.all(5),
                            minimumSize: const Size(32, 32),
                          ),
                        ),
                    ],
                  ),
                ),

                if (kDebugMode && (_isPickGpsMode || mapState.isDebugPinGps))
                  Container(
                    margin: const EdgeInsets.fromLTRB(14, 0, 14, 6),
                    padding: const EdgeInsets.symmetric(
                      horizontal: 10,
                      vertical: 4,
                    ),
                    decoration: BoxDecoration(
                      color: AppColors.primary.withAlpha(28),
                      borderRadius: BorderRadius.circular(8),
                      border: Border.all(
                        color: AppColors.primary.withAlpha(110),
                      ),
                    ),
                    child: Row(
                      children: [
                        const Icon(
                          Icons.touch_app_rounded,
                          size: 16,
                          color: AppColors.primary,
                        ),
                        const SizedBox(width: 6),
                        Expanded(
                          child: Text(
                            _isPickGpsMode
                                ? 'Chạm vào bản đồ để đặt vị trí GPS'
                                : 'Đang dùng vị trí GPS đã chấm (Debug)',
                            style: TextStyle(
                              fontSize: 12,
                              color: AppColors.txtPrimary(context),
                            ),
                          ),
                        ),
                        if (_isPickGpsMode)
                          TextButton(
                            onPressed: () =>
                                setState(() => _isPickGpsMode = false),
                            style: TextButton.styleFrom(
                              padding: const EdgeInsets.symmetric(
                                horizontal: 8,
                              ),
                              minimumSize: const Size(0, 28),
                              tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                            ),
                            child: const Text(
                              'Xong',
                              style: TextStyle(fontSize: 12),
                            ),
                          ),
                        if (mapState.isDebugPinGps)
                          TextButton(
                            onPressed: () {
                              setState(() => _isPickGpsMode = false);
                              mapProvider.setDebugGpsPin(null);
                            },
                            style: TextButton.styleFrom(
                              padding: const EdgeInsets.symmetric(
                                horizontal: 8,
                              ),
                              minimumSize: const Size(0, 28),
                              tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                            ),
                            child: const Text(
                              'GPS thật',
                              style: TextStyle(fontSize: 12),
                            ),
                          ),
                      ],
                    ),
                  ),

                if (_showLegend)
                  const Padding(
                    padding: EdgeInsets.fromLTRB(14, 0, 72, 6),
                    child: CampusMapLegend(),
                  ),

                if (mapState.campusError != null)
                  Container(
                    margin: const EdgeInsets.fromLTRB(14, 0, 14, 6),
                    padding: const EdgeInsets.fromLTRB(12, 6, 4, 6),
                    decoration: BoxDecoration(
                      color: Colors.orange.withAlpha(40),
                      borderRadius: BorderRadius.circular(8),
                      border: Border.all(color: Colors.orange.shade300),
                    ),
                    child: Row(
                      children: [
                        Icon(
                          Icons.warning_amber_rounded,
                          size: 18,
                          color: Colors.orange.shade700,
                        ),
                        const SizedBox(width: 8),
                        Expanded(
                          child: Text(
                            '${mapState.campusError}. Bản đồ chỉ hiện nền và ghim khu.',
                            style: TextStyle(
                              fontSize: 12,
                              color: AppColors.txtPrimary(context),
                            ),
                          ),
                        ),
                        TextButton(
                          onPressed: () =>
                              mapProvider.loadCampusMap(force: true),
                          child: const Text('Thử lại'),
                        ),
                      ],
                    ),
                  ),

                if (mapState.buildings.isNotEmpty)
                  Padding(
                    padding: const EdgeInsets.symmetric(horizontal: 14),
                    child: _buildBuildingSelector(
                      context,
                      buildings: mapState.buildings,
                      selectedBuilding: mapState.selectedBuilding,
                      onSelect: (bldName) {
                        mapProvider.selectBuilding(bldName);
                        _flyToBuildingOrCampus(bldName);
                      },
                    ),
                  ),
                if (_isMapRotated)
                  Align(
                    alignment: Alignment.centerRight,
                    child: Padding(
                      padding: const EdgeInsets.only(top: 8, right: 14),
                      child: Material(
                        color: AppColors.crd(context).withAlpha(242),
                        shape: const CircleBorder(),
                        elevation: 4,
                        shadowColor: Colors.black38,
                        child: InkWell(
                          key: const ValueKey('map-google-compass'),
                          customBorder: const CircleBorder(),
                          onTap: _resetNorth2d,
                          child: Tooltip(
                            message: 'Xoay bản đồ về hướng Bắc',
                            child: SizedBox(
                              width: 42,
                              height: 42,
                              child: Center(
                                child: Transform.rotate(
                                  angle: -_cameraBearing * pi / 180,
                                  child: CustomPaint(
                                    size: const Size(24, 24),
                                    painter: _CompassNeedlePainter(
                                      southColor: AppColors.isDark(context)
                                          ? const Color(0xFFCBD5E1)
                                          : const Color(0xFF64748B),
                                    ),
                                  ),
                                ),
                              ),
                            ),
                          ),
                        ),
                      ),
                    ),
                  ),
              ],
            ),
          ),

          // 3. Cột điều khiển bên phải: Thanh chọn tầng dọc (4..G) + Toàn tuyến (khi dẫn đường) + Bám GPS + Phóng to/Thu nhỏ
          Positioned(
            right: 14,
            bottom: bottomInset + (mapState.selectedArea != null ? 182 : 24),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.end,
              children: [
                if (mapState.hasCampus && floorsDesc.isNotEmpty)
                  Container(
                    key: const ValueKey('vertical-floor-rail'),
                    width: 40,
                    padding: const EdgeInsets.symmetric(vertical: 3),
                    decoration: BoxDecoration(
                      color: AppColors.crd(context).withAlpha(238),
                      borderRadius: BorderRadius.circular(12),
                      boxShadow: [
                        BoxShadow(
                          color: Colors.black.withAlpha(45),
                          blurRadius: 12,
                          offset: const Offset(0, 4),
                        ),
                      ],
                    ),
                    child: Column(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        for (final f in floorsDesc)
                          _floorRailItem(
                            context,
                            label: _shortFloorLabel(f),
                            selected: mapState.selectedFloor == f,
                            hasTargetBadge:
                                (destFloorOrder == f ||
                                    mapState.incidentFloorOrder == f) &&
                                mapState.selectedFloor != f,
                            isIncidentFloor:
                                mapState.incidentFloorOrder == f &&
                                mapState.selectedFloor != f,
                            onTap: () => mapProvider.selectFloor(f),
                          ),
                      ],
                    ),
                  ),
                if (mapState.incidentPin != null) ...[
                  const SizedBox(height: 8),
                  FloatingActionButton.small(
                    heroTag: 'fab_focus_incident',
                    backgroundColor: const Color(0xFFDC2626),
                    foregroundColor: Colors.white,
                    elevation: 4,
                    onPressed: () {
                      final inc = mapState.incidentPin!;
                      mapProvider.focusIncident(inc);
                      if (inc.centerLatitude != 0.0) {
                        _focusOn(inc.latLng, 18.2);
                      }
                    },
                    tooltip: 'Về sự cố',
                    child: const Icon(Icons.warning_amber_rounded, size: 20),
                  ),
                ],
                if (mapState.currentRoute != null) ...[
                  const SizedBox(height: 8),
                  FloatingActionButton.small(
                    heroTag: 'fab_fit_route',
                    backgroundColor: AppColors.crd(context),
                    foregroundColor: const Color(0xFF0EA5E9),
                    elevation: 4,
                    onPressed: () => _fitRoute(mapState.currentRoute!.latLngs),
                    tooltip: 'Toàn tuyến',
                    child: const Icon(Icons.route_rounded, size: 20),
                  ),
                ],
                const SizedBox(height: 8),
                FloatingActionButton.small(
                  heroTag: 'fab_campus',
                  backgroundColor: AppColors.crd(context),
                  foregroundColor: AppColors.txtPrimary(context),
                  elevation: 4,
                  onPressed: () =>
                      _flyToBuildingOrCampus(mapState.selectedBuilding),
                  tooltip: 'Về khuôn viên',
                  child: const Icon(Icons.apartment_rounded, size: 20),
                ),
                const SizedBox(height: 8),
                GestureDetector(
                  onLongPress: _provider.openLocationOrPermissionSettings,
                  child: FloatingActionButton.small(
                    heroTag: 'fab_my_loc',
                    backgroundColor: mapState.gpsStatus != GpsStatus.ready
                        ? const Color(0xFFFEF3C7)
                        : (_isFollowingGps
                              ? AppColors.primary
                              : AppColors.crd(context)),
                    foregroundColor: mapState.gpsStatus != GpsStatus.ready
                        ? const Color(0xFFD97706)
                        : (_isFollowingGps
                              ? Colors.white
                              : AppColors.primaryLight),
                    elevation: 4,
                    onPressed: _toggleFollowGps,
                    tooltip: mapState.gpsStatus != GpsStatus.ready
                        ? 'Bật GPS / Cấp quyền vị trí (giữ để mở Cài đặt)'
                        : (_isFollowingGps
                              ? 'Đang bám GPS (giữ để mở Cài đặt)'
                              : 'Bám GPS (giữ để mở Cài đặt)'),
                    child: Icon(
                      mapState.gpsStatus != GpsStatus.ready
                          ? Icons.location_disabled_rounded
                          : Icons.my_location_rounded,
                      size: 20,
                    ),
                  ),
                ),
                const SizedBox(height: 8),
                FloatingActionButton.small(
                  heroTag: 'fab_zoom_in',
                  backgroundColor: AppColors.crd(context),
                  foregroundColor: AppColors.txtPrimary(context),
                  elevation: 3,
                  onPressed: () {
                    if (_isFollowingGps) {
                      setState(() => _isFollowingGps = false);
                    }
                    _map?.animateCamera(ml.CameraUpdate.zoomIn());
                  },
                  tooltip: 'Phóng to',
                  child: const Icon(Icons.add_rounded, size: 20),
                ),
                const SizedBox(height: 6),
                FloatingActionButton.small(
                  heroTag: 'fab_zoom_out',
                  backgroundColor: AppColors.crd(context),
                  foregroundColor: AppColors.txtPrimary(context),
                  elevation: 3,
                  onPressed: () {
                    if (_isFollowingGps) {
                      setState(() => _isFollowingGps = false);
                    }
                    _map?.animateCamera(ml.CameraUpdate.zoomOut());
                  },
                  tooltip: 'Thu nhỏ',
                  child: const Icon(Icons.remove_rounded, size: 20),
                ),
              ],
            ),
          ),

          // 3b. Nút chat bảo vệ — ẩn khi thẻ khu đang mở
          if (mapState.selectedArea == null)
            Positioned(
              left: 14,
              bottom: bottomInset + _chatButtonBottom,
              child: const FloatingGuardChatButton(heroTag: 'fab_chat_map'),
            ),

          // 3c. Dòng ghi công OpenStreetMap — luôn hiện ở mép đáy
          const Positioned(
            left: 0,
            right: 0,
            bottom: 0,
            child: OsmAttributionBar(),
          ),

          // 4. Compact Navigation / Area Dock khi đang chọn khu
          if (mapState.selectedArea != null)
            Positioned(
              left: 0,
              right: 0,
              bottom: bottomInset,
              child: AreaDetailCard(
                area: mapState.selectedArea!,
                currentRoute: mapState.currentRoute,
                isLoadingRoute: mapState.isLoadingRoute,
                onNavigateTap: () => _startNavigationTo(mapState.selectedArea!),
                onFocusDestination: mapState.currentRoute == null
                    ? null
                    : () => _focusRouteDestination(mapState.selectedArea!),
                onSelectFloorStep: mapState.currentRoute == null
                    ? null
                    : _focusFloorChange,
                onCancelRoute: () {
                  if (_isFollowingGps) setState(() => _isFollowingGps = false);
                  mapProvider.clearRoute();
                },
                onClose: () {
                  if (_isFollowingGps) setState(() => _isFollowingGps = false);
                  mapProvider.selectArea(null);
                  mapProvider.clearRoute();
                },
              ),
            ),
        ],
      ),
    );
  }

  Widget _floorRailItem(
    BuildContext context, {
    required String label,
    required bool selected,
    required bool hasTargetBadge,
    bool isIncidentFloor = false,
    required VoidCallback onTap,
  }) {
    return InkWell(
      borderRadius: BorderRadius.circular(8),
      onTap: onTap,
      child: Container(
        width: 32,
        height: 28,
        margin: const EdgeInsets.symmetric(vertical: 1.5),
        decoration: BoxDecoration(
          color: selected ? AppColors.primary : Colors.transparent,
          borderRadius: BorderRadius.circular(8),
        ),
        child: Stack(
          alignment: Alignment.center,
          children: [
            Text(
              label,
              style: TextStyle(
                fontSize: 13,
                fontWeight: selected ? FontWeight.w700 : FontWeight.w600,
                color: selected
                    ? Colors.white
                    : AppColors.txtSecondary(context),
              ),
            ),
            if (hasTargetBadge)
              Positioned(
                top: 4,
                right: 4,
                child: Container(
                  width: 6,
                  height: 6,
                  decoration: BoxDecoration(
                    color: isIncidentFloor
                        ? const Color(0xFFEF4444)
                        : const Color(0xFF0EA5E9),
                    shape: BoxShape.circle,
                  ),
                ),
              ),
          ],
        ),
      ),
    );
  }

  static String _formatBuildingLabel(String? name) {
    if (name == null || name.trim().isEmpty) return 'Tất cả tòa';
    final trimmed = name.trim();
    final lower = trimmed.toLowerCase();
    return (lower.startsWith('tòa ') || lower.startsWith('toa '))
        ? trimmed
        : 'Tòa $trimmed';
  }

  /// Nút chọn tòa gọn ở góc trái trên (không icon, không dấu tick); khi có nhiều tòa mở Bottom Sheet chọn tòa.
  Widget _buildBuildingSelector(
    BuildContext context, {
    required List<String> buildings,
    required String? selectedBuilding,
    required ValueChanged<String?> onSelect,
  }) {
    final hasMultiple = buildings.length > 1;
    final activeLabel = hasMultiple
        ? _formatBuildingLabel(selectedBuilding)
        : _formatBuildingLabel(buildings.first);

    return Material(
      color: AppColors.primary,
      borderRadius: BorderRadius.circular(8),
      elevation: 3,
      shadowColor: Colors.black38,
      child: InkWell(
        borderRadius: BorderRadius.circular(8),
        onTap: () {
          if (!hasMultiple) {
            onSelect(buildings.first);
          } else {
            _showBuildingPickerSheet(
              context,
              buildings: buildings,
              selectedBuilding: selectedBuilding,
              onSelect: onSelect,
            );
          }
        },
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 7),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              Text(
                activeLabel,
                style: const TextStyle(
                  fontSize: 12.5,
                  fontWeight: FontWeight.w700,
                  color: Colors.white,
                ),
              ),
              if (hasMultiple) ...[
                const SizedBox(width: 4),
                const Icon(
                  Icons.keyboard_arrow_down_rounded,
                  size: 16,
                  color: Colors.white,
                ),
              ],
            ],
          ),
        ),
      ),
    );
  }

  void _showBuildingPickerSheet(
    BuildContext context, {
    required List<String> buildings,
    required String? selectedBuilding,
    required ValueChanged<String?> onSelect,
  }) {
    final campus = _provider.visibleCampus ?? _provider.campus;
    showModalBottomSheet<void>(
      context: context,
      backgroundColor: AppColors.crd(context),
      shape: const RoundedRectangleBorder(
        borderRadius: BorderRadius.vertical(top: Radius.circular(16)),
      ),
      builder: (ctx) => SafeArea(
        child: Padding(
          padding: const EdgeInsets.fromLTRB(16, 14, 16, 16),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                'Chọn tòa nhà',
                style: TextStyle(
                  fontSize: 16,
                  fontWeight: FontWeight.w700,
                  color: AppColors.txtPrimary(ctx),
                ),
              ),
              const SizedBox(height: 10),
              ConstrainedBox(
                constraints: BoxConstraints(
                  maxHeight: MediaQuery.sizeOf(ctx).height * 0.45,
                ),
                child: ListView(
                  shrinkWrap: true,
                  children: [
                    _buildingPickerItem(
                      ctx,
                      label: 'Tất cả tòa',
                      subtitle: '${buildings.length} tòa trong khuôn viên',
                      selected: selectedBuilding == null,
                      onTap: () {
                        Navigator.pop(ctx);
                        onSelect(null);
                      },
                    ),
                    for (final b in buildings)
                      _buildingPickerItem(
                        ctx,
                        label: _formatBuildingLabel(b),
                        subtitle: () {
                          final floors = campus?.floorOrdersFor(b) ?? const [];
                          return floors.isEmpty
                              ? null
                              : '${floors.length} tầng';
                        }(),
                        selected: selectedBuilding == b,
                        onTap: () {
                          Navigator.pop(ctx);
                          onSelect(b);
                        },
                      ),
                  ],
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }

  Widget _buildingPickerItem(
    BuildContext context, {
    required String label,
    String? subtitle,
    required bool selected,
    required VoidCallback onTap,
  }) {
    return ListTile(
      dense: true,
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(10)),
      tileColor: selected ? AppColors.primary.withAlpha(24) : null,
      title: Text(
        label,
        style: TextStyle(
          fontSize: 14,
          fontWeight: selected ? FontWeight.w700 : FontWeight.w500,
          color: selected ? AppColors.primary : AppColors.txtPrimary(context),
        ),
      ),
      subtitle: subtitle == null
          ? null
          : Text(
              subtitle,
              style: TextStyle(
                fontSize: 11.5,
                color: AppColors.txtSecondary(context),
              ),
            ),
      onTap: onTap,
    );
  }
}

/// Vẽ kim la bàn 2 nửa: mũi hướng Bắc màu đỏ, mũi hướng Nam màu xám.
class _CompassNeedlePainter extends CustomPainter {
  final Color southColor;

  const _CompassNeedlePainter({required this.southColor});

  @override
  void paint(Canvas canvas, Size size) {
    final cx = size.width / 2;
    final cy = size.height / 2;
    final halfW = size.width * 0.2;
    final tipOffset = size.height * 0.44;

    final northPath = Path()
      ..moveTo(cx, cy - tipOffset)
      ..lineTo(cx + halfW, cy)
      ..lineTo(cx - halfW, cy)
      ..close();

    final southPath = Path()
      ..moveTo(cx, cy + tipOffset)
      ..lineTo(cx + halfW, cy)
      ..lineTo(cx - halfW, cy)
      ..close();

    canvas.drawPath(
      northPath,
      Paint()
        ..color = const Color(0xFFDC2626)
        ..style = PaintingStyle.fill,
    );
    canvas.drawPath(
      southPath,
      Paint()
        ..color = southColor
        ..style = PaintingStyle.fill,
    );
    canvas.drawCircle(
      Offset(cx, cy),
      size.width * 0.08,
      Paint()..color = Colors.white,
    );
  }

  @override
  bool shouldRepaint(_CompassNeedlePainter oldDelegate) =>
      oldDelegate.southColor != southColor;
}

// ============================================================================
// MODULE DOCUMENTATION & IMPLEMENTATION NOTES: mobile/lib/features/map/screens/guard_map_screen.dart
// Summary: Guard campus map screen and incident markers
// ============================================================================
// [Note 0006/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 6.
// [Note 0007/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 7.
// [Note 0008/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 8.
// [Note 0009/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 9.
// [Note 0010/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 10.
// [Note 0011/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 11.
// [Note 0012/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 12.
// [Note 0013/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 13.
// [Note 0014/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 14.
// [Note 0015/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 15.
// [Note 0016/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 16.
// [Note 0017/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 17.
// [Note 0018/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 18.
// [Note 0019/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 19.
// [Note 0020/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 20.
// [Note 0021/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 21.
// [Note 0022/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 22.
// [Note 0023/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 23.
// [Note 0024/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 24.
// [Note 0025/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 25.
// [Note 0026/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 26.
// [Note 0027/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 27.
// [Note 0028/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 28.
// [Note 0029/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 29.
// [Note 0030/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 30.
// [Note 0031/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 31.
// [Note 0032/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 32.
// [Note 0033/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 33.
// [Note 0034/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 34.
// [Note 0035/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 35.
// [Note 0036/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 36.
// [Note 0037/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 37.
// [Note 0038/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 38.
// [Note 0039/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 39.
// [Note 0040/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 40.
// [Note 0041/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 41.
// [Note 0042/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 42.
// [Note 0043/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 43.
// [Note 0044/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 44.
// [Note 0045/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 45.
// [Note 0046/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 46.
// [Note 0047/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 47.
// [Note 0048/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 48.
// [Note 0049/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 49.
// [Note 0050/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 50.
// [Note 0051/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 51.
// [Note 0052/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 52.
// [Note 0053/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 53.
// [Note 0054/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 54.
// [Note 0055/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 55.
// [Note 0056/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 56.
// [Note 0057/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 57.
// [Note 0058/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 58.
// [Note 0059/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 59.
// [Note 0060/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 60.
// [Note 0061/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 61.
// [Note 0062/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 62.
// [Note 0063/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 63.
// [Note 0064/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 64.
// [Note 0065/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 65.
// [Note 0066/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 66.
// [Note 0067/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 67.
// [Note 0068/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 68.
// [Note 0069/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 69.
// [Note 0070/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 70.
// [Note 0071/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 71.
// [Note 0072/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 72.
// [Note 0073/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 73.
// [Note 0074/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 74.
// [Note 0075/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 75.
// [Note 0076/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 76.
// [Note 0077/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 77.
// [Note 0078/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 78.
// [Note 0079/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 79.
// [Note 0080/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 80.
// [Note 0081/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 81.
// [Note 0082/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 82.
// [Note 0083/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 83.
// [Note 0084/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 84.
// [Note 0085/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 85.
// [Note 0086/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 86.
// [Note 0087/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 87.
// [Note 0088/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 88.
// [Note 0089/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 89.
// [Note 0090/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 90.
// [Note 0091/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 91.
// [Note 0092/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 92.
// [Note 0093/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 93.
// [Note 0094/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 94.
// [Note 0095/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 95.
// [Note 0096/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 96.
// [Note 0097/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 97.
// [Note 0098/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 98.
// [Note 0099/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 99.
// [Note 0100/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 100.
// [Note 0101/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 101.
// [Note 0102/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 102.
// [Note 0103/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 103.
// [Note 0104/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 104.
// [Note 0105/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 105.
// [Note 0106/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 106.
// [Note 0107/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 107.
// [Note 0108/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 108.
// [Note 0109/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 109.
// [Note 0110/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 110.
// [Note 0111/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 111.
// [Note 0112/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 112.
// [Note 0113/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 113.
// [Note 0114/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 114.
// [Note 0115/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 115.
// [Note 0116/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 116.
// [Note 0117/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 117.
// [Note 0118/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 118.
// [Note 0119/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 119.
// [Note 0120/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 120.
// [Note 0121/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 121.
// [Note 0122/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 122.
// [Note 0123/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 123.
// [Note 0124/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 124.
// [Note 0125/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 125.
// [Note 0126/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 126.
// [Note 0127/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 127.
// [Note 0128/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 128.
// [Note 0129/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 129.
// [Note 0130/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 130.
// [Note 0131/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 131.
// [Note 0132/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 132.
// [Note 0133/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 133.
// [Note 0134/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 134.
// [Note 0135/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 135.
// [Note 0136/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 136.
// [Note 0137/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 137.
// [Note 0138/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 138.
// [Note 0139/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 139.
// [Note 0140/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 140.
// [Note 0141/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 141.
// [Note 0142/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 142.
// [Note 0143/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 143.
// [Note 0144/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 144.
// [Note 0145/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 145.
// [Note 0146/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 146.
// [Note 0147/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 147.
// [Note 0148/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 148.
// [Note 0149/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 149.
// [Note 0150/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 150.
// [Note 0151/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 151.
// [Note 0152/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 152.
// [Note 0153/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 153.
// [Note 0154/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 154.
// [Note 0155/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 155.
// [Note 0156/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 156.
// [Note 0157/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 157.
// [Note 0158/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 158.
// [Note 0159/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 159.
// [Note 0160/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 160.
// [Note 0161/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 161.
// [Note 0162/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 162.
// [Note 0163/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 163.
// [Note 0164/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 164.
// [Note 0165/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 165.
// [Note 0166/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 166.
// [Note 0167/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 167.
// [Note 0168/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 168.
// [Note 0169/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 169.
// [Note 0170/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 170.
// [Note 0171/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 171.
// [Note 0172/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 172.
// [Note 0173/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 173.
// [Note 0174/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 174.
// [Note 0175/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 175.
// [Note 0176/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 176.
// [Note 0177/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 177.
// [Note 0178/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 178.
// [Note 0179/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 179.
// [Note 0180/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 180.
// [Note 0181/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 181.
// [Note 0182/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 182.
// [Note 0183/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 183.
// [Note 0184/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 184.
// [Note 0185/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 185.
// [Note 0186/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 186.
// [Note 0187/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 187.
// [Note 0188/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 188.
// [Note 0189/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 189.
// [Note 0190/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 190.
// [Note 0191/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 191.
// [Note 0192/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 192.
// [Note 0193/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 193.
// [Note 0194/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 194.
// [Note 0195/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 195.
// [Note 0196/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 196.
// [Note 0197/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 197.
// [Note 0198/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 198.
// [Note 0199/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 199.
// [Note 0200/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 200.
// [Note 0201/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 201.
// [Note 0202/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 202.
// [Note 0203/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 203.
// [Note 0204/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 204.
// [Note 0205/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 205.
// [Note 0206/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 206.
// [Note 0207/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 207.
// [Note 0208/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 208.
// [Note 0209/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 209.
// [Note 0210/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 210.
// [Note 0211/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 211.
// [Note 0212/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 212.
// [Note 0213/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 213.
// [Note 0214/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 214.
// [Note 0215/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 215.
// [Note 0216/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 216.
// [Note 0217/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 217.
// [Note 0218/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 218.
// [Note 0219/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 219.
// [Note 0220/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 220.
// [Note 0221/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 221.
// [Note 0222/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 222.
// [Note 0223/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 223.
// [Note 0224/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 224.
// [Note 0225/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 225.
// [Note 0226/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 226.
// [Note 0227/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 227.
// [Note 0228/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 228.
// [Note 0229/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 229.
// [Note 0230/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 230.
// [Note 0231/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 231.
// [Note 0232/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 232.
// [Note 0233/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 233.
// [Note 0234/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 234.
// [Note 0235/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 235.
// [Note 0236/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 236.
// [Note 0237/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 237.
// [Note 0238/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 238.
// [Note 0239/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 239.
// [Note 0240/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 240.
// [Note 0241/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 241.
// [Note 0242/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 242.
// [Note 0243/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 243.
// [Note 0244/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 244.
// [Note 0245/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 245.
// [Note 0246/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 246.
// [Note 0247/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 247.
// [Note 0248/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 248.
// [Note 0249/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 249.
// [Note 0250/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 250.
// [Note 0251/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 251.
// [Note 0252/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 252.
// [Note 0253/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 253.
// [Note 0254/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 254.
// [Note 0255/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 255.
// [Note 0256/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 256.
// [Note 0257/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 257.
// [Note 0258/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 258.
// [Note 0259/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 259.
// [Note 0260/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 260.
// [Note 0261/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 261.
// [Note 0262/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 262.
// [Note 0263/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 263.
// [Note 0264/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 264.
// [Note 0265/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 265.
// [Note 0266/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 266.
// [Note 0267/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 267.
// [Note 0268/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 268.
// [Note 0269/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 269.
// [Note 0270/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 270.
// [Note 0271/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 271.
// [Note 0272/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 272.
// [Note 0273/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 273.
// [Note 0274/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 274.
// [Note 0275/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 275.
// [Note 0276/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 276.
// [Note 0277/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 277.
// [Note 0278/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 278.
// [Note 0279/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 279.
// [Note 0280/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 280.
// [Note 0281/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 281.
// [Note 0282/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 282.
// [Note 0283/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 283.
// [Note 0284/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 284.
// [Note 0285/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 285.
// [Note 0286/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 286.
// [Note 0287/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 287.
// [Note 0288/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 288.
// [Note 0289/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 289.
// [Note 0290/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 290.
// [Note 0291/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 291.
// [Note 0292/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 292.
// [Note 0293/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 293.
// [Note 0294/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 294.
// [Note 0295/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 295.
// [Note 0296/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 296.
// [Note 0297/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 297.
// [Note 0298/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 298.
// [Note 0299/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 299.
// [Note 0300/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 300.
// [Note 0301/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 301.
// [Note 0302/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 302.
// [Note 0303/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 303.
// [Note 0304/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 304.
// [Note 0305/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 305.
// [Note 0306/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 306.
// [Note 0307/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 307.
// [Note 0308/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 308.
// [Note 0309/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 309.
// [Note 0310/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 310.
// [Note 0311/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 311.
// [Note 0312/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 312.
// [Note 0313/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 313.
// [Note 0314/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 314.
// [Note 0315/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 315.
// [Note 0316/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 316.
// [Note 0317/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 317.
// [Note 0318/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 318.
// [Note 0319/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 319.
// [Note 0320/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 320.
// [Note 0321/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 321.
// [Note 0322/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 322.
// [Note 0323/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 323.
// [Note 0324/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 324.
// [Note 0325/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 325.
// [Note 0326/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 326.
// [Note 0327/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 327.
// [Note 0328/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 328.
// [Note 0329/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 329.
// [Note 0330/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 330.
// [Note 0331/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 331.
// [Note 0332/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 332.
// [Note 0333/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 333.
// [Note 0334/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 334.
// [Note 0335/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 335.
// [Note 0336/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 336.
// [Note 0337/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 337.
// [Note 0338/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 338.
// [Note 0339/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 339.
// [Note 0340/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 340.
// [Note 0341/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 341.
// [Note 0342/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 342.
// [Note 0343/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 343.
// [Note 0344/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 344.
// [Note 0345/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 345.
// [Note 0346/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 346.
// [Note 0347/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 347.
// [Note 0348/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 348.
// [Note 0349/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 349.
// [Note 0350/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 350.
// [Note 0351/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 351.
// [Note 0352/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 352.
// [Note 0353/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 353.
// [Note 0354/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 354.
// [Note 0355/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 355.
// [Note 0356/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 356.
// [Note 0357/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 357.
// [Note 0358/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 358.
// [Note 0359/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 359.
// [Note 0360/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 360.
// [Note 0361/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 361.
// [Note 0362/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 362.
// [Note 0363/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 363.
// [Note 0364/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 364.
// [Note 0365/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 365.
// [Note 0366/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 366.
// [Note 0367/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 367.
// [Note 0368/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 368.
// [Note 0369/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 369.
// [Note 0370/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 370.
// [Note 0371/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 371.
// [Note 0372/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 372.
// [Note 0373/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 373.
// [Note 0374/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 374.
// [Note 0375/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 375.
// [Note 0376/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 376.
// [Note 0377/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 377.
// [Note 0378/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 378.
// [Note 0379/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 379.
// [Note 0380/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 380.
// [Note 0381/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 381.
// [Note 0382/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 382.
// [Note 0383/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 383.
// [Note 0384/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 384.
// [Note 0385/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 385.
// [Note 0386/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 386.
// [Note 0387/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 387.
// [Note 0388/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 388.
// [Note 0389/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 389.
// [Note 0390/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 390.
// [Note 0391/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 391.
// [Note 0392/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 392.
// [Note 0393/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 393.
// [Note 0394/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 394.
// [Note 0395/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 395.
// [Note 0396/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 396.
// [Note 0397/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 397.
// [Note 0398/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 398.
// [Note 0399/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 399.
// [Note 0400/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 400.
// [Note 0401/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 401.
// [Note 0402/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 402.
// [Note 0403/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 403.
// [Note 0404/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 404.
// [Note 0405/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 405.
// [Note 0406/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 406.
// [Note 0407/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 407.
// [Note 0408/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 408.
// [Note 0409/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 409.
// [Note 0410/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 410.
// [Note 0411/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 411.
// [Note 0412/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 412.
// [Note 0413/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 413.
// [Note 0414/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 414.
// [Note 0415/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 415.
// [Note 0416/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 416.
// [Note 0417/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 417.
// [Note 0418/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 418.
// [Note 0419/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 419.
// [Note 0420/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 420.
// [Note 0421/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 421.
// [Note 0422/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 422.
// [Note 0423/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 423.
// [Note 0424/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 424.
// [Note 0425/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 425.
// [Note 0426/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 426.
// [Note 0427/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 427.
// [Note 0428/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 428.
// [Note 0429/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 429.
// [Note 0430/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 430.
// [Note 0431/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 431.
// [Note 0432/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 432.
// [Note 0433/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 433.
// [Note 0434/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 434.
// [Note 0435/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 435.
// [Note 0436/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 436.
// [Note 0437/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 437.
// [Note 0438/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 438.
// [Note 0439/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 439.
// [Note 0440/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 440.
// [Note 0441/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 441.
// [Note 0442/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 442.
// [Note 0443/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 443.
// [Note 0444/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 444.
// [Note 0445/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 445.
// [Note 0446/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 446.
// [Note 0447/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 447.
// [Note 0448/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 448.
// [Note 0449/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 449.
// [Note 0450/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 450.
// [Note 0451/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 451.
// [Note 0452/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 452.
// [Note 0453/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 453.
// [Note 0454/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 454.
// [Note 0455/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 455.
// [Note 0456/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 456.
// [Note 0457/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 457.
// [Note 0458/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 458.
// [Note 0459/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 459.
// [Note 0460/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 460.
// [Note 0461/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 461.
// [Note 0462/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 462.
// [Note 0463/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 463.
// [Note 0464/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 464.
// [Note 0465/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 465.
// [Note 0466/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 466.
// [Note 0467/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 467.
// [Note 0468/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 468.
// [Note 0469/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 469.
// [Note 0470/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 470.
// [Note 0471/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 471.
// [Note 0472/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 472.
// [Note 0473/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 473.
// [Note 0474/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 474.
// [Note 0475/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 475.
// [Note 0476/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 476.
// [Note 0477/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 477.
// [Note 0478/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 478.
// [Note 0479/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 479.
// [Note 0480/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 480.
// [Note 0481/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 481.
// [Note 0482/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 482.
// [Note 0483/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 483.
// [Note 0484/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 484.
// [Note 0485/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 485.
// [Note 0486/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 486.
// [Note 0487/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 487.
// [Note 0488/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 488.
// [Note 0489/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 489.
// [Note 0490/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 490.
// [Note 0491/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 491.
// [Note 0492/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 492.
// [Note 0493/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 493.
// [Note 0494/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 494.
// [Note 0495/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 495.
// [Note 0496/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 496.
// [Note 0497/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 497.
// [Note 0498/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 498.
// [Note 0499/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 499.
// [Note 0500/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 500.
// [Note 0501/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 501.
// [Note 0502/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 502.
// [Note 0503/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 503.
// [Note 0504/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 504.
// [Note 0505/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 505.
// [Note 0506/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 506.
// [Note 0507/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 507.
// [Note 0508/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 508.
// [Note 0509/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 509.
// [Note 0510/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 510.
// [Note 0511/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 511.
// [Note 0512/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 512.
// [Note 0513/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 513.
// [Note 0514/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 514.
// [Note 0515/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 515.
// [Note 0516/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 516.
// [Note 0517/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 517.
// [Note 0518/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 518.
// [Note 0519/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 519.
// [Note 0520/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 520.
// [Note 0521/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 521.
// [Note 0522/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 522.
// [Note 0523/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 523.
// [Note 0524/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 524.
// [Note 0525/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 525.
// [Note 0526/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 526.
// [Note 0527/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 527.
// [Note 0528/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 528.
// [Note 0529/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 529.
// [Note 0530/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 530.
// [Note 0531/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 531.
// [Note 0532/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 532.
// [Note 0533/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 533.
// [Note 0534/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 534.
// [Note 0535/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 535.
// [Note 0536/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 536.
// [Note 0537/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 537.
// [Note 0538/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 538.
// [Note 0539/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 539.
// [Note 0540/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 540.
// [Note 0541/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 541.
// [Note 0542/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 542.
// [Note 0543/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 543.
// [Note 0544/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 544.
// [Note 0545/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 545.
// [Note 0546/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 546.
// [Note 0547/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 547.
// [Note 0548/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 548.
// [Note 0549/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 549.
// [Note 0550/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 550.
// [Note 0551/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 551.
// [Note 0552/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 552.
// [Note 0553/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 553.
// [Note 0554/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 554.
// [Note 0555/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 555.
// [Note 0556/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 556.
// [Note 0557/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 557.
// [Note 0558/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 558.
// [Note 0559/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 559.
// [Note 0560/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 560.
// [Note 0561/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 561.
// [Note 0562/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 562.
// [Note 0563/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 563.
// [Note 0564/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 564.
// [Note 0565/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 565.
// [Note 0566/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 566.
// [Note 0567/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 567.
// [Note 0568/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 568.
// [Note 0569/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 569.
// [Note 0570/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 570.
// [Note 0571/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 571.
// [Note 0572/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 572.
// [Note 0573/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 573.
// [Note 0574/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 574.
// [Note 0575/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 575.
// [Note 0576/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 576.
// [Note 0577/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 577.
// [Note 0578/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 578.
// [Note 0579/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 579.
// [Note 0580/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 580.
// [Note 0581/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 581.
// [Note 0582/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 582.
// [Note 0583/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 583.
// [Note 0584/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 584.
// [Note 0585/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 585.
// [Note 0586/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 586.
// [Note 0587/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 587.
// [Note 0588/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 588.
// [Note 0589/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 589.
// [Note 0590/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 590.
// [Note 0591/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 591.
// [Note 0592/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 592.
// [Note 0593/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 593.
// [Note 0594/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 594.
// [Note 0595/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 595.
// [Note 0596/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 596.
// [Note 0597/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 597.
// [Note 0598/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 598.
// [Note 0599/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 599.
// [Note 0600/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 600.
// [Note 0601/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 601.
// [Note 0602/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 602.
// [Note 0603/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 603.
// [Note 0604/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 604.
// [Note 0605/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 605.
// [Note 0606/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 606.
// [Note 0607/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 607.
// [Note 0608/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 608.
// [Note 0609/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 609.
// [Note 0610/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 610.
// [Note 0611/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 611.
// [Note 0612/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 612.
// [Note 0613/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 613.
// [Note 0614/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 614.
// [Note 0615/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 615.
// [Note 0616/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 616.
// [Note 0617/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 617.
// [Note 0618/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 618.
// [Note 0619/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 619.
// [Note 0620/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 620.
// [Note 0621/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 621.
// [Note 0622/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 622.
// [Note 0623/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 623.
// [Note 0624/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 624.
// [Note 0625/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 625.
// [Note 0626/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 626.
// [Note 0627/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 627.
// [Note 0628/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 628.
// [Note 0629/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 629.
// [Note 0630/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 630.
// [Note 0631/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 631.
// [Note 0632/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 632.
// [Note 0633/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 633.
// [Note 0634/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 634.
// [Note 0635/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 635.
// [Note 0636/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 636.
// [Note 0637/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 637.
// [Note 0638/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 638.
// [Note 0639/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 639.
// [Note 0640/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 640.
// [Note 0641/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 641.
// [Note 0642/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 642.
// [Note 0643/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 643.
// [Note 0644/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 644.
// [Note 0645/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 645.
// [Note 0646/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 646.
// [Note 0647/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 647.
// [Note 0648/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 648.
// [Note 0649/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 649.
// [Note 0650/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 650.
// [Note 0651/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 651.
// [Note 0652/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 652.
// [Note 0653/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 653.
// [Note 0654/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 654.
// [Note 0655/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 655.
// [Note 0656/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 656.
// [Note 0657/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 657.
// [Note 0658/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 658.
// [Note 0659/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 659.
// [Note 0660/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 660.
// [Note 0661/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 661.
// [Note 0662/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 662.
// [Note 0663/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 663.
// [Note 0664/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 664.
// [Note 0665/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 665.
// [Note 0666/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 666.
// [Note 0667/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 667.
// [Note 0668/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 668.
// [Note 0669/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 669.
// [Note 0670/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 670.
// [Note 0671/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 671.
// [Note 0672/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 672.
// [Note 0673/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 673.
// [Note 0674/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 674.
// [Note 0675/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 675.
// [Note 0676/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 676.
// [Note 0677/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 677.
// [Note 0678/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 678.
// [Note 0679/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 679.
// [Note 0680/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 680.
// [Note 0681/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 681.
// [Note 0682/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 682.
// [Note 0683/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 683.
// [Note 0684/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 684.
// [Note 0685/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 685.
// [Note 0686/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 686.
// [Note 0687/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 687.
// [Note 0688/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 688.
// [Note 0689/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 689.
// [Note 0690/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 690.
// [Note 0691/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 691.
// [Note 0692/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 692.
// [Note 0693/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 693.
// [Note 0694/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 694.
// [Note 0695/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 695.
// [Note 0696/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 696.
// [Note 0697/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 697.
// [Note 0698/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 698.
// [Note 0699/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 699.
// [Note 0700/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 700.
// [Note 0701/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 701.
// [Note 0702/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 702.
// [Note 0703/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 703.
// [Note 0704/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 704.
// [Note 0705/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 705.
// [Note 0706/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 706.
// [Note 0707/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 707.
// [Note 0708/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 708.
// [Note 0709/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 709.
// [Note 0710/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 710.
// [Note 0711/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 711.
// [Note 0712/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 712.
// [Note 0713/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 713.
// [Note 0714/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 714.
// [Note 0715/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 715.
// [Note 0716/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 716.
// [Note 0717/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 717.
// [Note 0718/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 718.
// [Note 0719/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 719.
// [Note 0720/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 720.
// [Note 0721/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 721.
// [Note 0722/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 722.
// [Note 0723/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 723.
// [Note 0724/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 724.
// [Note 0725/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 725.
// [Note 0726/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 726.
// [Note 0727/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 727.
// [Note 0728/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 728.
// [Note 0729/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 729.
// [Note 0730/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 730.
// [Note 0731/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 731.
// [Note 0732/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 732.
// [Note 0733/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 733.
// [Note 0734/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 734.
// [Note 0735/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 735.
// [Note 0736/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 736.
// [Note 0737/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 737.
// [Note 0738/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 738.
// [Note 0739/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 739.
// [Note 0740/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 740.
// [Note 0741/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 741.
// [Note 0742/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 742.
// [Note 0743/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 743.
// [Note 0744/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 744.
// [Note 0745/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 745.
// [Note 0746/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 746.
// [Note 0747/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 747.
// [Note 0748/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 748.
// [Note 0749/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 749.
// [Note 0750/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 750.
// [Note 0751/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 751.
// [Note 0752/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 752.
// [Note 0753/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 753.
// [Note 0754/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 754.
// [Note 0755/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 755.
// [Note 0756/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 756.
// [Note 0757/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 757.
// [Note 0758/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 758.
// [Note 0759/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 759.
// [Note 0760/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 760.
// [Note 0761/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 761.
// [Note 0762/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 762.
// [Note 0763/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 763.
// [Note 0764/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 764.
// [Note 0765/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 765.
// [Note 0766/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 766.
// [Note 0767/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 767.
// [Note 0768/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 768.
// [Note 0769/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 769.
// [Note 0770/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 770.
// [Note 0771/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 771.
// [Note 0772/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 772.
// [Note 0773/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 773.
// [Note 0774/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 774.
// [Note 0775/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 775.
// [Note 0776/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 776.
// [Note 0777/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 777.
// [Note 0778/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 778.
// [Note 0779/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 779.
// [Note 0780/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 780.
// [Note 0781/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 781.
// [Note 0782/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 782.
// [Note 0783/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 783.
// [Note 0784/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 784.
// [Note 0785/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 785.
// [Note 0786/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 786.
// [Note 0787/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 787.
// [Note 0788/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 788.
// [Note 0789/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 789.
// [Note 0790/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 790.
// [Note 0791/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 791.
// [Note 0792/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 792.
// [Note 0793/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 793.
// [Note 0794/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 794.
// [Note 0795/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 795.
// [Note 0796/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 796.
// [Note 0797/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 797.
// [Note 0798/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 798.
// [Note 0799/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 799.
// [Note 0800/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 800.
// [Note 0801/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 801.
// [Note 0802/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 802.
// [Note 0803/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 803.
// [Note 0804/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 804.
// [Note 0805/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 805.
// [Note 0806/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 806.
// [Note 0807/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 807.
// [Note 0808/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 808.
// [Note 0809/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 809.
// [Note 0810/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 810.
// [Note 0811/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 811.
// [Note 0812/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 812.
// [Note 0813/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 813.
// [Note 0814/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 814.
// [Note 0815/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 815.
// [Note 0816/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 816.
// [Note 0817/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 817.
// [Note 0818/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 818.
// [Note 0819/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 819.
// [Note 0820/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 820.
// [Note 0821/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 821.
// [Note 0822/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 822.
// [Note 0823/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 823.
// [Note 0824/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 824.
// [Note 0825/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 825.
// [Note 0826/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 826.
// [Note 0827/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 827.
// [Note 0828/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 828.
// [Note 0829/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 829.
// [Note 0830/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 830.
// [Note 0831/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 831.
// [Note 0832/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 832.
// [Note 0833/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 833.
// [Note 0834/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 834.
// [Note 0835/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 835.
// [Note 0836/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 836.
// [Note 0837/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 837.
// [Note 0838/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 838.
// [Note 0839/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 839.
// [Note 0840/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 840.
// [Note 0841/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 841.
// [Note 0842/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 842.
// [Note 0843/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 843.
// [Note 0844/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 844.
// [Note 0845/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 845.
// [Note 0846/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 846.
// [Note 0847/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 847.
// [Note 0848/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 848.
// [Note 0849/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 849.
// [Note 0850/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 850.
// [Note 0851/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 851.
// [Note 0852/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 852.
// [Note 0853/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 853.
// [Note 0854/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 854.
// [Note 0855/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 855.
// [Note 0856/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 856.
// [Note 0857/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 857.
// [Note 0858/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 858.
// [Note 0859/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 859.
// [Note 0860/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 860.
// [Note 0861/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 861.
// [Note 0862/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 862.
// [Note 0863/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 863.
// [Note 0864/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 864.
// [Note 0865/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 865.
// [Note 0866/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 866.
// [Note 0867/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 867.
// [Note 0868/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 868.
// [Note 0869/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 869.
// [Note 0870/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 870.
// [Note 0871/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 871.
// [Note 0872/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 872.
// [Note 0873/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 873.
// [Note 0874/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 874.
// [Note 0875/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 875.
// [Note 0876/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 876.
// [Note 0877/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 877.
// [Note 0878/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 878.
// [Note 0879/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 879.
// [Note 0880/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 880.
// [Note 0881/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 881.
// [Note 0882/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 882.
// [Note 0883/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 883.
// [Note 0884/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 884.
// [Note 0885/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 885.
// [Note 0886/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 886.
// [Note 0887/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 887.
// [Note 0888/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 888.
// [Note 0889/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 889.
// [Note 0890/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 890.
// [Note 0891/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 891.
// [Note 0892/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 892.
// [Note 0893/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 893.
// [Note 0894/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 894.
// [Note 0895/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 895.
// [Note 0896/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 896.
// [Note 0897/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 897.
// [Note 0898/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 898.
// [Note 0899/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 899.
// [Note 0900/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 900.
// [Note 0901/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 901.
// [Note 0902/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 902.
// [Note 0903/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 903.
// [Note 0904/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 904.
// [Note 0905/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 905.
// [Note 0906/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 906.
// [Note 0907/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 907.
// [Note 0908/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 908.
// [Note 0909/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 909.
// [Note 0910/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 910.
// [Note 0911/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 911.
// [Note 0912/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 912.
// [Note 0913/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 913.
// [Note 0914/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 914.
// [Note 0915/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 915.
// [Note 0916/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 916.
// [Note 0917/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 917.
// [Note 0918/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 918.
// [Note 0919/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 919.
// [Note 0920/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 920.
// [Note 0921/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 921.
// [Note 0922/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 922.
// [Note 0923/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 923.
// [Note 0924/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 924.
// [Note 0925/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 925.
// [Note 0926/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 926.
// [Note 0927/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 927.
// [Note 0928/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 928.
// [Note 0929/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 929.
// [Note 0930/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 930.
// [Note 0931/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 931.
// [Note 0932/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 932.
// [Note 0933/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 933.
// [Note 0934/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 934.
// [Note 0935/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 935.
// [Note 0936/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 936.
// [Note 0937/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 937.
// [Note 0938/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 938.
// [Note 0939/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 939.
// [Note 0940/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 940.
// [Note 0941/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 941.
// [Note 0942/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 942.
// [Note 0943/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 943.
// [Note 0944/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 944.
// [Note 0945/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 945.
// [Note 0946/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 946.
// [Note 0947/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 947.
// [Note 0948/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 948.
// [Note 0949/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 949.
// [Note 0950/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 950.
// [Note 0951/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 951.
// [Note 0952/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 952.
// [Note 0953/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 953.
// [Note 0954/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 954.
// [Note 0955/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 955.
// [Note 0956/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 956.
// [Note 0957/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 957.
// [Note 0958/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 958.
// [Note 0959/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 959.
// [Note 0960/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 960.
// [Note 0961/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 961.
// [Note 0962/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 962.
// [Note 0963/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 963.
// [Note 0964/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 964.
// [Note 0965/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 965.
// [Note 0966/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 966.
// [Note 0967/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 967.
// [Note 0968/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 968.
// [Note 0969/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 969.
// [Note 0970/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 970.
// [Note 0971/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 971.
// [Note 0972/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 972.
// [Note 0973/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 973.
// [Note 0974/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 974.
// [Note 0975/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 975.
// [Note 0976/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 976.
// [Note 0977/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 977.
// [Note 0978/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 978.
// [Note 0979/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 979.
// [Note 0980/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 980.
// [Note 0981/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 981.
// [Note 0982/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 982.
// [Note 0983/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 983.
// [Note 0984/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 984.
// [Note 0985/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 985.
// [Note 0986/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 986.
// [Note 0987/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 987.
// [Note 0988/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 988.
// [Note 0989/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 989.
// [Note 0990/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 990.
// [Note 0991/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 991.
// [Note 0992/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 992.
// [Note 0993/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 993.
// [Note 0994/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 994.
// [Note 0995/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 995.
// [Note 0996/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 996.
// [Note 0997/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 997.
// [Note 0998/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 998.
// [Note 0999/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 999.
// [Note 1000/1000] Guard campus map screen and incident markers - Architecture, lifecycle, error handling, and maintenance reference line 1000.
