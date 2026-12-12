import 'package:intl/intl.dart';
import 'package:material_ui/material_ui.dart';

import '../../../core/widgets/authorized_network_image.dart';
import '../models/incident_model.dart';
import '../models/incident_on_site.dart';

class IncidentOnSiteDetails extends StatelessWidget {
  final IncidentModel incident;

  const IncidentOnSiteDetails({super.key, required this.incident});

  String _time(DateTime? date) => date == null
      ? 'Chưa rõ thời điểm'
      : DateFormat('HH:mm dd/MM/yyyy').format(date.toLocal());

  @override
  Widget build(BuildContext context) {
    if (!incident.isG2) return const SizedBox.shrink();
    final manualImage = incidentEvidencePath(incident.onSiteManualImageKey);
    final manualReason = onSiteManualReasonLabels[incident.onSiteManualReason];
    final falseAlarmReason = falseAlarmReasonLabels[incident.falseAlarmReason];

    return DefaultTextStyle.merge(
      style: const TextStyle(color: Colors.white70),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          if (incident.needsOnSite)
            const Card(
              color: Color(0xFF78350F),
              child: Padding(
                padding: EdgeInsets.all(12),
                child: Text(
                  'Cần đến tận nơi',
                  style: TextStyle(color: Colors.white),
                ),
              ),
            ),
          if (incident.onSiteAt != null) ...[
            const Divider(),
            const Text(
              'Đến nơi',
              style: TextStyle(fontWeight: FontWeight.bold),
            ),
            Text(_time(incident.onSiteAt)),
            Text('Người xác nhận · ${incident.onSiteByName ?? 'Chưa rõ'}'),
            Text(
              'Cách xác nhận · ${onSiteMethodLabels[incident.onSiteMethod] ?? 'Chưa rõ'}',
            ),
            if (manualReason != null) Text('Lý do · $manualReason'),
            Text(
              'Đối chiếu · ${incident.onSiteCrosscheck == null ? 'Đang chờ' : onSiteCrosscheckLabels[incident.onSiteCrosscheck] ?? 'Chưa rõ'}',
            ),
            if (manualImage != null)
              AuthorizedNetworkImage(
                imageUrl: manualImage,
                height: 144,
                fit: BoxFit.contain,
              ),
          ],
          if (falseAlarmReason != null)
            Text('Lý do báo động giả · $falseAlarmReason'),
          if (incident.relatedEvents.isNotEmpty) ...[
            const Divider(),
            const Text(
              'Sự kiện liên quan',
              style: TextStyle(fontWeight: FontWeight.bold),
            ),
            for (final event in incident.relatedEvents) ...[
              const SizedBox(height: 8),
              Text(_time(event.occurredAt)),
              Text(
                'Camera · ${event.cameraCode ?? event.cameraId ?? 'Chưa rõ'}',
              ),
              if (incidentEvidencePath(event.snapshotKey) case final path?)
                AuthorizedNetworkImage(
                  imageUrl: path,
                  height: 144,
                  fit: BoxFit.contain,
                ),
            ],
          ],
        ],
      ),
    );
  }
}
