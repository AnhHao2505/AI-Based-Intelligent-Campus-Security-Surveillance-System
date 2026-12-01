import 'package:material_ui/material_ui.dart';
import 'package:provider/provider.dart';
import '../models/incident_model.dart';
import '../models/incident_resolution_rules.dart';
import '../providers/incident_provider.dart';
import '../../../core/widgets/authorized_network_image.dart';

class IncidentDetailSheet extends StatefulWidget {
  final IncidentModel incident;
  final VoidCallback onResolved;
  final VoidCallback? onCancelNavigation;

  const IncidentDetailSheet({
    super.key,
    required this.incident,
    required this.onResolved,
    this.onCancelNavigation,
  });

  static void show({
    required BuildContext context,
    required IncidentModel incident,
    required VoidCallback onResolved,
    VoidCallback? onCancelNavigation,
  }) {
    showModalBottomSheet(
      context: context,
      isScrollControlled: true,
      backgroundColor: Colors.transparent,
      builder: (ctx) => IncidentDetailSheet(
        incident: incident,
        onResolved: onResolved,
        onCancelNavigation: onCancelNavigation,
      ),
    );
  }

  @override
  State<IncidentDetailSheet> createState() => _IncidentDetailSheetState();
}

class _IncidentDetailSheetState extends State<IncidentDetailSheet> {
  bool _isExpanded = false;
  String _outcome = IncidentResolutionRules.outcomeVerified;
  // null = chưa chọn biện pháp (bị đặt lại khi đổi kết quả), chưa gửi được
  String? _category = 'REMINDED_DISPERSED';
  // Lỗi lần gửi gần nhất, hiện ngay trong panel (SnackBar của trang bên dưới bị panel modal che)
  String? _submitError;
  final TextEditingController _notesController = TextEditingController();

  @override
  void dispose() {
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

  void _submitResolution(BuildContext context) async {
    final category = _category;
    if (category == null) return;
    final provider = context.read<IncidentProvider>();
    final messenger = ScaffoldMessenger.of(context);
    final route = ModalRoute.of(context);
    final navigator = Navigator.of(context);
    setState(() => _submitError = null);
    final success = await provider.resolveIncident(
      outcome: _outcome,
      resolutionCategory: category,
      resolutionNotes: _notesController.text.trim().isNotEmpty
          ? _notesController.text.trim()
          : null,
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
      // Thông điệp lấy nguyên từ body lỗi backend (ApiClient.formatError -> message)
      setState(() => _submitError = provider.errorMessage);
    }
  }

  @override
  Widget build(BuildContext context) {
    final provider = context.watch<IncidentProvider>();
    // Dropdown chỉ hiện biện pháp hợp lệ với kết quả đang chọn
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
                          widget.incident.eventTypeDisplay,
                          style: const TextStyle(
                            color: Colors.white,
                            fontSize: 15,
                            fontWeight: FontWeight.bold,
                          ),
                        ),
                        Text(
                          widget.incident.isCorridor
                              ? [
                                  widget.incident.displayLocationName,
                                  if (widget.incident.displayBuildingFloor !=
                                      null)
                                    widget.incident.displayBuildingFloor!,
                                ].join(' • ')
                              : '${widget.incident.cameraCode} • ${widget.incident.displayLocationName}',
                          style: const TextStyle(
                            color: Colors.white70,
                            fontSize: 13,
                          ),
                        ),
                      ],
                    ),
                  ),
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
              if (widget.incident.imageUrl != null &&
                  widget.incident.imageUrl!.trim().isNotEmpty) ...[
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
                            imageUrl: widget.incident.imageUrl,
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

              // Expanded Resolution Form
              if (_isExpanded) ...[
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
                        label: const Center(
                          child: FittedBox(
                            fit: BoxFit.scaleDown,
                            child: Text('Có sự cố (Xác thực)'),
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
                        onSelected: (val) {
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
                        label: const Center(
                          child: FittedBox(
                            fit: BoxFit.scaleDown,
                            child: Text('Báo động giả / Nhầm'),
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
                        onSelected: (val) {
                          if (val) {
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
                  onChanged: (val) {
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
                  if (!_isExpanded)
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
                  if (_isExpanded) ...[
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
                            provider.isResolveLoading || _category == null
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
