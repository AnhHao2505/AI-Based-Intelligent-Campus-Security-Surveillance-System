import 'package:material_ui/material_ui.dart';

Future<({String reason, String notes})?> askIncidentReason(
  BuildContext context, {
  required String title,
  required Map<String, String> reasons,
  required String action,
  String? message,
  bool includeNotes = false,
}) {
  String? reason;
  var notes = '';
  return showDialog<({String reason, String notes})>(
    context: context,
    builder: (dialogContext) => StatefulBuilder(
      builder: (context, setState) => AlertDialog(
        title: Text(title),
        content: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              if (message != null) Text(message),
              DropdownButtonFormField<String>(
                isExpanded: true,
                decoration: const InputDecoration(labelText: 'Chọn lý do'),
                items: [
                  for (final entry in reasons.entries)
                    DropdownMenuItem(
                      value: entry.key,
                      child: Text(entry.value),
                    ),
                ],
                onChanged: (value) => setState(() => reason = value),
              ),
              if (includeNotes)
                TextField(
                  decoration: const InputDecoration(
                    labelText: 'Ghi chú (tùy chọn)',
                  ),
                  maxLines: 2,
                  onChanged: (value) => notes = value,
                ),
            ],
          ),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(dialogContext),
            child: const Text('Huỷ'),
          ),
          FilledButton(
            onPressed: reason == null
                ? null
                : () => Navigator.pop(dialogContext, (
                    reason: reason!,
                    notes: notes.trim(),
                  )),
            child: Text(action),
          ),
        ],
      ),
    ),
  );
}
