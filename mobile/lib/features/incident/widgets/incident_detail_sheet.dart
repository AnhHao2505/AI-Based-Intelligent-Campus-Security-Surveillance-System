import 'dart:async';

import 'package:dio/dio.dart';
import 'package:material_ui/material_ui.dart';
import 'package:provider/provider.dart';
import '../models/incident_action_errors.dart';
import '../models/incident_model.dart';
import '../models/incident_on_site.dart';
import '../models/incident_resolution_rules.dart';
import '../providers/incident_provider.dart';
import '../services/incident_camera.dart';
import '../services/incident_service.dart';
import 'incident_on_site_details.dart';
import 'incident_reason_dialog.dart';
import '../../../core/widgets/authorized_network_image.dart';

class IncidentDetailSheet extends StatefulWidget {
  final IncidentModel incident;
  final VoidCallback onResolved;
  final VoidCallback? onReleased;
  final VoidCallback? onCancelNavigation;
  final String? guardId;

  const IncidentDetailSheet({
    super.key,
    required this.incident,
    required this.onResolved,
    this.onReleased,
    this.onCancelNavigation,
    this.guardId,
  });

  static void show({
    required BuildContext context,
    required IncidentModel incident,
    required VoidCallback onResolved,
    VoidCallback? onReleased,
    VoidCallback? onCancelNavigation,
    String? guardId,
  }) {
    showModalBottomSheet(
      context: context,
      isScrollControlled: true,
      backgroundColor: Colors.transparent,
      builder: (ctx) => IncidentDetailSheet(
        incident: incident,
        onResolved: onResolved,
        onReleased: onReleased,
        onCancelNavigation: onCancelNavigation,
        guardId: guardId,
      ),
    );
  }

  @override
  State<IncidentDetailSheet> createState() => _IncidentDetailSheetState();
}

class _IncidentDetailSheetState extends State<IncidentDetailSheet> {
  late bool _isExpanded = widget.incident.isSuspiciousMovingObject;
  bool _isConfirmingOnSite = false;
  bool _isUploadingPhoto = false;
  bool _isChoosingFalseAlarm = false;
  bool _isReleasing = false;
  String? _actionError;
  late IncidentModel _incident = widget.incident;
  StreamSubscription<Map<String, dynamic>?>? _g2Subscription;
  int _detailRevision = 0;
  int _ownershipRevision = 0;
  bool _refreshingDetail = false;
  bool _refreshAgain = false;

  @override
  void initState() {
    super.initState();
    if (!_incident.isSuspiciousMovingObject) return;
    final provider = context.read<IncidentProvider>();
    _g2Subscription = provider.g2DetailUpdates.listen(_handleDetailUpdate);
    if (!_incident.isResolved) unawaited(_refreshDetail(provider.incidentService));
  }

  void _handleDetailUpdate(Map<String, dynamic>? update) {
    if (update != null) {
      final id = (update['incidentId'] ?? update['id'])?.toString();
      if (id != _incident.id) return;
      final status = update['status']?.toString();
      final arrival = update['onSiteAt'] != null && !update.containsKey('claimedById');
      final hasClaimChange = update.containsKey('claimedById');
      final resolved = status?.startsWith('RESOLVED') ?? false;
      if (!arrival && !hasClaimChange && !resolved && update['strangerAttached'] != true) return;

      if ((!arrival || (_incident.isClaimed && _incident.claimedById == update['onSiteById']?.toString())) &&
          (arrival || hasClaimChange || resolved)) {
        _applyDetailSnapshot(IncidentModel.fromJson({
          ..._incident.toJson(),
          ...update,
          if (status == 'NEW') 'onSiteManualImageKey': null,
        }));
      }
    }
    _detailRevision++;
    unawaited(_refreshDetail(context.read<IncidentProvider>().incidentService));
  }

  Future<void> _refreshDetail(IncidentService service) async {
    if (_refreshingDetail) {
      _refreshAgain = true;
      return;
    }
    _refreshingDetail = true;
    try {
      do {
        _refreshAgain = false;
        final revision = _detailRevision;
        try {
          final incident = _incident;
          final candidates = incident.isResolved
              ? await service.getIncidents(status: incident.status)
              : await service.getActiveIncidents();
          if (!mounted || revision != _detailRevision) continue;

          var latest = candidates.where((candidate) => candidate.id == incident.id).firstOrNull;
          if (latest == null && !incident.isResolved && !incident.isNew) {
            // Sự cố có thể đã được kết luận lúc mất kết nối.
            final history = await service.getIncidents(building: incident.building);
            if (!mounted || revision != _detailRevision) continue;
            latest = history.where((candidate) => candidate.id == incident.id).firstOrNull;
          }
          if (latest != null) _applyDetailSnapshot(latest);
        } catch (_) {
          // Giữ dữ liệu hiện có khi mất mạng; STOMP sẽ yêu cầu thử lại lúc kết nối lại.
        }
      } while (mounted && _refreshAgain);
    } finally {
      _refreshingDetail = false;
    }
  }

  void _applyDetailSnapshot(IncidentModel latest) {
    if (_incident.status != latest.status ||
        _incident.claimedById != latest.claimedById) {
      _ownershipRevision++;
    }
    setState(() {
      _incident = latest;
      if (_submitError == arrivalRequiredMessage && !latest.needsOnSite) {
        _submitError = null;
      }
    });
  }

  bool get _canResolve => _incident.isHeldBy(widget.guardId);

  bool get _canRelease => _incident.isSuspiciousMovingObject && _canResolve;

  Future<void> _releaseIncident() async {
    if (!_canRelease || _isReleasing) return;
    final provider = context.read<IncidentProvider>();
    final route = ModalRoute.of(context);
    final navigator = Navigator.of(context);
    final messenger = ScaffoldMessenger.of(context);
    setState(() {
      _isReleasing = true;
      _actionError = null;
    });
    try {
      final confirmed = await showDialog<bool>(
        context: context,
        builder: (dialogContext) => AlertDialog(
          title: const Text('Trả lại sự cố?'),
          content: const Text('Sự cố sẽ chuyển về chờ tiếp nhận để điều phối lại.'),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(dialogContext, false),
              child: const Text('Huỷ'),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(dialogContext, true),
              child: const Text('Trả lại'),
            ),
          ],
        ),
      );
      if (!mounted || confirmed != true || !_canRelease) return;
      final released = await provider.releaseIncident(_incident.id);
      if (!mounted) return;
      if (released == null) {
        setState(() => _actionError = provider.errorMessage);
        _handleDetailUpdate(null);
        return;
      }
      _detailRevision++;
      _applyDetailSnapshot(released);
      widget.onReleased?.call();
      if (route is PopupRoute && route.isCurrent) navigator.pop();
      messenger.showSnackBar(const SnackBar(content: Text('Đã trả lại sự cố để điều phối lại.')));
    } finally {
      if (mounted) setState(() => _isReleasing = false);
    }
  }

  Future<void> _confirmOnSite() async {
    if (_isConfirmingOnSite || !_incident.canConfirmOnSite(widget.guardId)) return;
    final provider = context.read<IncidentProvider>();
    setState(() {
      _isConfirmingOnSite = true;
      _actionError = null;
    });

    try {
      final photo = await captureIncidentPhoto();
      if (!mounted || photo == null || !_incident.canConfirmOnSite(widget.guardId)) return;
      final selection = await askIncidentReason(
        context,
        title: 'Xác nhận đến nơi',
        reasons: onSiteManualReasonLabels,
        action: 'Gửi xác nhận',
      );
      if (!mounted || selection == null || !_incident.canConfirmOnSite(widget.guardId)) return;
      final incidentId = _incident.id;
      final ownershipRevision = _ownershipRevision;
      setState(() => _isUploadingPhoto = true);
      final response = await provider.incidentService.confirmOnSite(
        incidentId,
        photo: photo,
        reason: selection.reason,
      );
      if (!mounted || !_canResolve || ownershipRevision != _ownershipRevision) return;
      if (response.incidentId != incidentId || !response.imageStored) {
        setState(() => _actionError = 'Không lưu được ảnh xác nhận. Vui lòng thử lại.');
        return;
      }
      _detailRevision++;
      _applyDetailSnapshot(IncidentModel.fromJson({
        ..._incident.toJson(),
        ...response.arrivalFields,
        'onSiteByName': _incident.onSiteByName ?? _incident.claimedByName,
      }));
      provider.recordOnSiteSnapshot(_incident);
    } on DioException catch (error) {
      if (mounted) {
        setState(() => _actionError = onSiteActionError(error));
        if (error.response?.statusCode == 403 ||
            incidentErrorCode(error) == 'INCIDENT_ONSITE_ALREADY_RECORDED') {
          _handleDetailUpdate(null);
        }
      }
    } catch (_) {
      if (mounted) {
        setState(() => _actionError = _isUploadingPhoto
            ? 'Không thể gửi xác nhận đến nơi. Vui lòng thử lại.'
            : 'Không chụp được ảnh. Hãy kiểm tra quyền camera và thử lại.');
      }
    } finally {
      if (mounted) {
        setState(() {
          _isConfirmingOnSite = false;
          _isUploadingPhoto = false;
        });
      }
    }
  }

  String _outcome = IncidentResolutionRules.outcomeVerified;
  // null = chưa chọn biện pháp (bị đặt lại khi đổi kết quả), chưa gửi được
  String? _category = 'REMINDED_DISPERSED';
  // Lỗi lần gửi gần nhất, hiện ngay trong panel (SnackBar của trang bên dưới bị panel modal che)
  String? _submitError;
  final TextEditingController _notesController = TextEditingController();

  @override
  void dispose() {
    unawaited(_g2Subscription?.cancel());
    _notesController.dispose();
    super.dispose();
  }

  /// Đổi kết quả; biện pháp không còn hợp lệ với kết quả mới thì để trống (quy tắc ở IncidentResolutionRules).
  /// [presetCategory]: biện pháp gợi ý sẵn khi chọn kết quả này.
  void _selectOutcome(String outcome, {String? presetCategory}) {
    setState(() {
      _outcome = outcome;
      _category = IncidentResolutionRules.categoryAfterOutcomeChange(
        outcome,
        presetCategory ?? _category,
      );
      _submitError = null;
    });
  }

  Future<void> _dismissAsFalseAlarm() async {
    if (!_canResolve || _incident.needsOnSite || _isChoosingFalseAlarm) return;
    setState(() => _isChoosingFalseAlarm = true);
    final selection = await askIncidentReason(
      context,
      title: 'Bạn có chắc đây là báo động giả?',
      message: 'Vui lòng xem lại vật thể bất thường này nếu cần. Nếu chắc chắn, nhấn Bỏ qua.',
      reasons: falseAlarmReasonLabels,
      action: 'Bỏ qua',
      includeNotes: true,
    );
    if (!mounted) return;
    setState(() => _isChoosingFalseAlarm = false);
    if (selection == null) return;
    await _submitResolution(context, falseAlarmReason: selection.reason, notes: selection.notes);
  }

  Future<void> _submitResolution(
    BuildContext context, {
    String? falseAlarmReason,
    String? notes,
  }) async {
    final isFalseAlarm = falseAlarmReason != null;
    final category = isFalseAlarm ? IncidentResolutionRules.categoryFalseAlarm : _category;
    if (category == null || !_canResolve || _incident.needsOnSite || _isConfirmingOnSite) return;
    final provider = context.read<IncidentProvider>();
    if (provider.isResolveLoading) return;
    final resolutionNotes = (notes ?? _notesController.text).trim();
    final messenger = ScaffoldMessenger.of(context);
    final route = ModalRoute.of(context);
    final navigator = Navigator.of(context);
    setState(() => _submitError = null);
    final success = await provider.resolveIncident(
      incidentId: _incident.id,
      outcome: isFalseAlarm ? IncidentResolutionRules.outcomeDismissed : _outcome,
      resolutionCategory: category,
      resolutionNotes: resolutionNotes.isEmpty ? null : resolutionNotes,
      falseAlarmReason: falseAlarmReason,
    );

    if (!mounted) return;

    if (success) {
      widget.onResolved();
      // Panel mở bằng showModalBottomSheet (route riêng): phải pop route thì panel mới đóng.
      // Sự cố đang xử lý đã được provider xoá (activeIncident = null) trong resolveIncident.
      if (route is PopupRoute && route.isCurrent) navigator.pop();
      messenger.showSnackBar(
        const SnackBar(
          content: Text('Đã hoàn tất xử lý và đóng sự cố thành công.'),
          backgroundColor: Color(0xFF10B981),
        ),
      );
    } else if (provider.errorMessage != null) {
      setState(() => _submitError = provider.errorMessage);
      if (provider.errorMessage == arrivalRequiredMessage) _handleDetailUpdate(null);
    }
  }

  @override
  Widget build(BuildContext context) {
    final provider = context.watch<IncidentProvider>();
    // Dropdown chỉ hiện biện pháp hợp lệ với kết quả đang chọn
    final resolutionLocked = _incident.needsOnSite && _canResolve;
    final actionInProgress = _isConfirmingOnSite || _isChoosingFalseAlarm || _isReleasing || provider.isResolveLoading;
    final resolutionUnavailable = resolutionLocked || actionInProgress;
    final allowedCategories = IncidentResolutionRules.allowedCategories(
      _outcome,
    );

    return Material(
      elevation: 16,
      borderRadius: const BorderRadius.vertical(top: Radius.circular(10)),
      color: const Color(0xFF0F172A),
      child: Container(
        decoration: BoxDecoration(
          borderRadius: const BorderRadius.vertical(top: Radius.circular(10)),
          border: Border.all(color: const Color(0xFF334155), width: 1.5),
        ),
        padding: EdgeInsets.only(
          left: 16,
          right: 16,
          top: 12,
          bottom: MediaQuery.of(context).viewInsets.bottom + 12,
        ),
        constraints: BoxConstraints(
          maxHeight: MediaQuery.of(context).size.height * 0.85,
        ),
        child: SingleChildScrollView(
          physics: const ClampingScrollPhysics(),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              // Drag handle
              Center(
                child: Container(
                  width: 36,
                  height: 4,
                  decoration: BoxDecoration(
                    color: const Color(0xFF64748B),
                    borderRadius: BorderRadius.circular(1),
                  ),
                ),
              ),
              const SizedBox(height: 8),

              // Title Header & Collapse Toggle
              Row(
                children: [
                  Container(
                    padding: const EdgeInsets.all(8),
                    decoration: BoxDecoration(
                      color: const Color(0xFFEF4444).withAlpha(51),
                      shape: BoxShape.circle,
                    ),
                    child: const Icon(
                      Icons.shield_outlined,
                      color: Color(0xFFEF4444),
                      size: 20,
                    ),
                  ),
                  const SizedBox(width: 10),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          _incident.eventTypeDisplay,
                          style: const TextStyle(
                            color: Colors.white,
                            fontSize: 15,
                            fontWeight: FontWeight.bold,
                          ),
                        ),
                        Text(
                          _incident.isCorridor
                              ? [
                                  _incident.displayLocationName,
                                  if (_incident.displayBuildingFloor !=
                                      null)
                                    _incident.displayBuildingFloor!,
                                ].join(' • ')
                              : '${_incident.cameraCode} • ${_incident.displayLocationName}',
                          style: const TextStyle(
                            color: Colors.white70,
                            fontSize: 13,
                          ),
                        ),
                      ],
                    ),
                  ),
                  if (_canResolve)
                    IconButton(
                      icon: Icon(
                        _isExpanded
                            ? Icons.keyboard_arrow_down
                            : Icons.keyboard_arrow_up,
                        color: Colors.white70,
                      ),
                      onPressed: () {
                        setState(() {
                          _isExpanded = !_isExpanded;
                        });
                      },
                    ),
                ],
              ),

              // Evidence Snapshot Card (Ảnh chụp bằng chứng quả tang từ AI)
              if (_incident.imageUrl != null &&
                  _incident.imageUrl!.trim().isNotEmpty) ...[
                const SizedBox(height: 10),
                Container(
                  decoration: BoxDecoration(
                    color: const Color(0xFF1E293B),
                    borderRadius: BorderRadius.circular(6),
                    border: Border.all(color: const Color(0xFF334155)),
                  ),
                  padding: const EdgeInsets.all(10),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      const Row(
                        children: [
                          Icon(
                            Icons.photo_camera_outlined,
                            size: 14,
                            color: Color(0xFFEF4444),
                          ),
                          SizedBox(width: 6),
                          Text(
                            'ẢNH BẰNG CHỨNG QUẢ TANG (AI)',
                            style: TextStyle(
                              color: Color(0xFF94A3B8),
                              fontSize: 11,
                              fontWeight: FontWeight.bold,
                              letterSpacing: 0.5,
                            ),
                          ),
                          Spacer(),
                          Text(
                            'Chạm để phóng to',
                            style: TextStyle(
                              color: Color(0xFF64748B),
                              fontSize: 10.5,
                            ),
                          ),
                        ],
                      ),
                      const SizedBox(height: 8),
                      ClipRRect(
                        borderRadius: BorderRadius.circular(4),
                        child: SizedBox(
                          width: double.infinity,
                          height: 160,
                          child: AuthorizedNetworkImage(
                            imageUrl: _incident.imageUrl,
                            width: double.infinity,
                            height: 160,
                            fit: BoxFit.contain,
                            borderRadius: BorderRadius.circular(4),
                            enableZoomOnTap: true,
                          ),
                        ),
                      ),
                    ],
                  ),
                ),
              ],

              IncidentOnSiteDetails(incident: _incident),
              if (_incident.canConfirmOnSite(widget.guardId) || _isUploadingPhoto)
                FilledButton.icon(
                  onPressed: actionInProgress ? null : _confirmOnSite,
                  icon: const Icon(Icons.photo_camera_outlined),
                  label: Text(_isUploadingPhoto ? 'Đang gửi ảnh...' : 'Tôi đã đến nơi'),
                ),
              if (_canRelease || _isReleasing)
                OutlinedButton.icon(
                  onPressed: actionInProgress ? null : _releaseIncident,
                  icon: const Icon(Icons.undo),
                  label: Text(_isReleasing ? 'Đang trả lại...' : 'Trả lại sự cố'),
                ),
              if (_actionError case final message?)
                Text(message, style: const TextStyle(color: Color(0xFFFCA5A5))),

              if (resolutionLocked)
                const Padding(
                  padding: EdgeInsets.symmetric(vertical: 8),
                  child: Text(arrivalRequiredMessage, style: TextStyle(color: Color(0xFFFCD34D))),
                ),

              // Expanded Resolution Form
              if (_isExpanded && _canResolve) ...[
                const Divider(color: Color(0xFF334155), height: 20),
                const Align(
                  alignment: Alignment.centerLeft,
                  child: Text(
                    'BÁO CÁO XỬ LÝ HIỆN TRƯỜNG',
                    style: TextStyle(
                      color: Color(0xFF94A3B8),
                      fontSize: 11,
                      fontWeight: FontWeight.w700,
                      letterSpacing: 0.8,
                    ),
                  ),
                ),
                const SizedBox(height: 10),

                // Outcome Selection
                Row(
                  children: [
                    Expanded(
                      child: ChoiceChip(
                        label: Center(
                          child: FittedBox(
                            fit: BoxFit.scaleDown,
                            child: Text(_incident.isSuspiciousMovingObject ? 'Xác nhận' : 'Có sự cố (Xác thực)'),
                          ),
                        ),
                        selected: _outcome == 'VERIFIED',
                        backgroundColor: const Color(0xFF1E293B),
                        selectedColor: const Color(0xFFDC2626),
                        side: BorderSide(
                          color: _outcome == 'VERIFIED'
                              ? const Color(0xFFDC2626)
                              : const Color(0xFF475569),
                        ),
                        labelStyle: TextStyle(
                          color: _outcome == 'VERIFIED'
                              ? Colors.white
                              : const Color(0xFFCBD5E1),
                          fontSize: 12,
                          fontWeight: FontWeight.w600,
                        ),
                        onSelected: resolutionUnavailable ? null : (val) {
                          if (val) {
                            _selectOutcome(
                              IncidentResolutionRules.outcomeVerified,
                            );
                          }
                        },
                      ),
                    ),
                    const SizedBox(width: 8),
                    Expanded(
                      child: ChoiceChip(
                        label: Center(
                          child: FittedBox(
                            fit: BoxFit.scaleDown,
                            child: Text(_incident.isSuspiciousMovingObject ? 'Bác bỏ' : 'Báo động giả / Nhầm'),
                          ),
                        ),
                        selected: _outcome == 'DISMISSED',
                        backgroundColor: const Color(0xFF1E293B),
                        selectedColor: const Color(0xFF475569),
                        side: BorderSide(
                          color: _outcome == 'DISMISSED'
                              ? const Color(0xFF64748B)
                              : const Color(0xFF475569),
                        ),
                        labelStyle: TextStyle(
                          color: _outcome == 'DISMISSED'
                              ? Colors.white
                              : const Color(0xFFCBD5E1),
                          fontSize: 12,
                          fontWeight: FontWeight.w600,
                        ),
                        onSelected: resolutionUnavailable ? null : (val) {
                          if (!val) return;
                          if (_incident.isSuspiciousMovingObject) {
                            _dismissAsFalseAlarm();
                          } else {
                            _selectOutcome(
                              IncidentResolutionRules.outcomeDismissed,
                              presetCategory:
                                  IncidentResolutionRules.categoryFalseAlarm,
                            );
                          }
                        },
                      ),
                    ),
                  ],
                ),
                const SizedBox(height: 10),

                // Resolution Category Dropdown
                DropdownButtonFormField<String>(
                  initialValue: _category,
                  hint: const Text(
                    'Chọn biện pháp xử lý',
                    style: TextStyle(color: Color(0xFF64748B), fontSize: 13),
                  ),
                  dropdownColor: const Color(0xFF1E293B),
                  style: const TextStyle(color: Colors.white, fontSize: 13),
                  iconEnabledColor: const Color(0xFF94A3B8),
                  decoration: InputDecoration(
                    labelText: 'Biện pháp xử lý',
                    labelStyle: const TextStyle(
                      color: Color(0xFF94A3B8),
                      fontSize: 13,
                    ),
                    floatingLabelStyle: const TextStyle(
                      color: Color(0xFF38BDF8),
                      fontSize: 13,
                    ),
                    filled: true,
                    fillColor: const Color(0xFF1E293B),
                    contentPadding: const EdgeInsets.symmetric(
                      horizontal: 12,
                      vertical: 10,
                    ),
                    enabledBorder: OutlineInputBorder(
                      borderSide: const BorderSide(color: Color(0xFF475569)),
                      borderRadius: BorderRadius.circular(4),
                    ),
                    focusedBorder: OutlineInputBorder(
                      borderSide: const BorderSide(color: Color(0xFF38BDF8)),
                      borderRadius: BorderRadius.circular(4),
                    ),
                  ),
                  items: allowedCategories.map((category) {
                    return DropdownMenuItem<String>(
                      value: category,
                      child: Text(
                        IncidentResolutionRules.categoryLabels[category]!,
                        style: const TextStyle(
                          color: Colors.white,
                          fontSize: 13,
                        ),
                      ),
                    );
                  }).toList(),
                  onChanged: resolutionUnavailable ? null : (val) {
                    if (val != null) {
                      setState(() {
                        _category = val;
                        _submitError = null;
                      });
                    }
                  },
                ),
                const SizedBox(height: 10),

                // Notes input
                TextField(
                  controller: _notesController,
                  enabled: !resolutionUnavailable,
                  maxLines: 2,
                  style: const TextStyle(color: Colors.white, fontSize: 13),
                  cursorColor: const Color(0xFF38BDF8),
                  decoration: InputDecoration(
                    hintText: 'Ghi chú hiện trường (tùy chọn)...',
                    hintStyle: const TextStyle(
                      color: Color(0xFF64748B),
                      fontSize: 13,
                    ),
                    filled: true,
                    fillColor: const Color(0xFF1E293B),
                    contentPadding: const EdgeInsets.all(12),
                    enabledBorder: OutlineInputBorder(
                      borderSide: const BorderSide(color: Color(0xFF475569)),
                      borderRadius: BorderRadius.circular(4),
                    ),
                    focusedBorder: OutlineInputBorder(
                      borderSide: const BorderSide(color: Color(0xFF38BDF8)),
                      borderRadius: BorderRadius.circular(4),
                    ),
                  ),
                ),
                const SizedBox(height: 12),

                // Lỗi gửi báo cáo (vd. 400 từ backend), hiện trong panel để không bị che
                if (_submitError != null) ...[
                  Container(
                    width: double.infinity,
                    padding: const EdgeInsets.all(10),
                    decoration: BoxDecoration(
                      color: const Color(0xFFEF4444).withAlpha(38),
                      borderRadius: BorderRadius.circular(4),
                      border: Border.all(color: const Color(0xFFEF4444)),
                    ),
                    child: Row(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        const Icon(
                          Icons.error_outline,
                          size: 16,
                          color: Color(0xFFFCA5A5),
                        ),
                        const SizedBox(width: 8),
                        Expanded(
                          child: Text(
                            _submitError!,
                            style: const TextStyle(
                              color: Color(0xFFFCA5A5),
                              fontSize: 12.5,
                            ),
                          ),
                        ),
                      ],
                    ),
                  ),
                  const SizedBox(height: 12),
                ],
              ],

              // Actions Row
              Row(
                children: [
                  if (_canResolve && !_isExpanded)
                    Expanded(
                      child: OutlinedButton(
                        onPressed: () {
                          setState(() {
                            _isExpanded = true;
                          });
                        },
                        style: OutlinedButton.styleFrom(
                          foregroundColor: Colors.white,
                          backgroundColor: const Color(0xFF1E293B),
                          side: const BorderSide(color: Color(0xFF475569)),
                          padding: const EdgeInsets.symmetric(vertical: 11),
                          shape: RoundedRectangleBorder(
                            borderRadius: BorderRadius.circular(4),
                          ),
                        ),
                        child: const Text(
                          'Báo cáo xử lý',
                          style: TextStyle(fontWeight: FontWeight.w600),
                        ),
                      ),
                    ),
                  if (_canResolve && _isExpanded) ...[
                    Expanded(
                      flex: 2,
                      child: OutlinedButton(
                        onPressed: () {
                          setState(() {
                            _isExpanded = false;
                          });
                        },
                        style: OutlinedButton.styleFrom(
                          foregroundColor: Colors.white,
                          backgroundColor: const Color(0xFF1E293B),
                          side: const BorderSide(color: Color(0xFF475569)),
                          padding: const EdgeInsets.symmetric(vertical: 12),
                          shape: RoundedRectangleBorder(
                            borderRadius: BorderRadius.circular(4),
                          ),
                        ),
                        child: const Text(
                          'Thu gọn',
                          style: TextStyle(fontWeight: FontWeight.w600),
                        ),
                      ),
                    ),
                    const SizedBox(width: 10),
                    Expanded(
                      flex: 3,
                      child: ElevatedButton.icon(
                        onPressed:
                            resolutionUnavailable || _category == null
                            ? null
                            : () => _submitResolution(context),
                        icon: provider.isResolveLoading
                            ? const SizedBox(
                                width: 16,
                                height: 16,
                                child: CircularProgressIndicator(
                                  strokeWidth: 2,
                                  color: Colors.white,
                                ),
                              )
                            : const Icon(Icons.check_circle_outline, size: 18),
                        label: Text(
                          provider.isResolveLoading
                              ? 'Đang gửi...'
                              : 'Xử lý xong',
                          style: const TextStyle(fontWeight: FontWeight.bold),
                        ),
                        style: ElevatedButton.styleFrom(
                          backgroundColor: const Color(0xFF10B981),
                          foregroundColor: Colors.white,
                          padding: const EdgeInsets.symmetric(vertical: 12),
                          shape: RoundedRectangleBorder(
                            borderRadius: BorderRadius.circular(4),
                          ),
                        ),
                      ),
                    ),
                  ],
                ],
              ),
            ],
          ),
        ),
      ),
    );
  }
}
