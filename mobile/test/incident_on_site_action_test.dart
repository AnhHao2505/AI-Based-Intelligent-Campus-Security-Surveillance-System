import 'dart:typed_data';

import 'package:dio/dio.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:guard_mobile_app/features/incident/models/incident_action_errors.dart';
import 'package:guard_mobile_app/features/incident/models/incident_model.dart';
import 'package:guard_mobile_app/features/incident/models/incident_on_site.dart';
import 'package:guard_mobile_app/features/incident/services/incident_camera.dart';
import 'package:guard_mobile_app/features/incident/widgets/incident_reason_dialog.dart';
import 'package:image/image.dart' as img;
import 'package:material_ui/material_ui.dart';

DioException incidentError(int status, String? code, [Object? fields]) {
  final request = RequestOptions(path: '/api/incidents/test');
  return DioException.badResponse(
    statusCode: status,
    requestOptions: request,
    response: Response(
      requestOptions: request,
      statusCode: status,
      data: {'errorCode': code, 'data': fields},
    ),
  );
}

void main() {
  test(
    'manual arrival is available only to the current holder of a pending G2 arrival',
    () {
      IncidentModel incident(Map<String, dynamic> patch) =>
          IncidentModel.fromJson({
            'eventType': 'SUSPICIOUS_MOVING_OBJECT',
            'requiresOnSite': true,
            'status': 'CLAIMED',
            'claimedById': 'guard-me',
            ...patch,
          });

      expect(incident({}).canConfirmOnSite('guard-me'), isTrue);
      expect(incident({}).canConfirmOnSite('colleague'), isFalse);
      expect(incident({}).canConfirmOnSite(null), isFalse);
      expect(
        incident({'requiresOnSite': false}).canConfirmOnSite('guard-me'),
        isFalse,
      );
      expect(
        incident({'eventType': 'UNKNOWN_PERSON'}).canConfirmOnSite('guard-me'),
        isFalse,
      );
      expect(incident({'status': 'NEW'}).canConfirmOnSite('guard-me'), isFalse);
      expect(
        incident({'status': 'RESOLVED_VERIFIED'}).canConfirmOnSite('guard-me'),
        isFalse,
      );
      expect(
        incident({
          'onSiteAt': '2026-12-12T23:00:00+07:00',
        }).canConfirmOnSite('guard-me'),
        isFalse,
      );
    },
  );

  test('parses the backend manual arrival response', () {
    final response = IncidentOnSiteResponse.fromJson({
      'incidentId': '7bb5d48a-a22b-4f6e-b12e-a83bbd008a84',
      'onSiteAt': '2026-12-12T22:15:00+07:00',
      'onSiteMethod': 'MANUAL',
      'onSiteManualReason': 'TOO_FAR',
      'onSiteManualImageKey': 'camera/arrival.jpg',
      'onSiteCrosscheck': null,
      'imageStored': true,
    });
    expect(response.incidentId, '7bb5d48a-a22b-4f6e-b12e-a83bbd008a84');
    expect(response.onSiteAt, DateTime.utc(2026, 12, 12, 15, 15));
    expect(response.onSiteMethod, 'MANUAL');
    expect(response.onSiteManualReason, 'TOO_FAR');
    expect(response.onSiteManualImageKey, 'camera/arrival.jpg');
    expect(response.onSiteCrosscheck, isNull);
    expect(response.imageStored, isTrue);
  });

  test('maps validation, holder, conflict, and storage errors', () {
    expect(
      onSiteActionError(
        incidentError(400, 'VALIDATION_ERROR', {'image': 'Ảnh phải là JPEG'}),
      ),
      'Ảnh phải là JPEG',
    );
    expect(
      onSiteActionError(incidentError(403, null)),
      'Chỉ bảo vệ đang giữ sự cố mới có thể xác nhận đến nơi.',
    );
    expect(
      onSiteActionError(incidentError(409, 'INCIDENT_ONSITE_ALREADY_RECORDED')),
      'Sự cố đã được ghi nhận bảo vệ đến nơi.',
    );
    for (final status in [400, 409]) {
      expect(
        onSiteActionError(
          incidentError(status, 'INCIDENT_ONSITE_NOT_APPLICABLE'),
        ),
        'Sự cố này không áp dụng xác nhận đến nơi.',
      );
    }
    expect(
      onSiteActionError(incidentError(503, 'INCIDENT_ONSITE_STORAGE_ERROR')),
      'Không lưu được ảnh xác nhận. Vui lòng thử lại.',
    );
  });

  test('maps resolve arrival and false alarm validation errors', () {
    expect(
      incidentResolutionError(incidentError(409, 'INCIDENT_ONSITE_REQUIRED')),
      arrivalRequiredMessage,
    );
    expect(
      incidentResolutionError(
        incidentError(400, 'VALIDATION_ERROR', {
          'falseAlarmReason': 'Bắt buộc',
        }),
      ),
      'Chọn lý do báo động giả trước khi bác bỏ sự cố.',
    );
  });

  test('maps release permission and conflict errors', () {
    expect(
      incidentReleaseError(incidentError(403, null)),
      'Chỉ bảo vệ đang giữ sự cố mới có thể trả lại.',
    );
    expect(
      incidentReleaseError(incidentError(409, 'INCIDENT_ALREADY_RESOLVED')),
      'Sự cố đã được xử lý hoặc trạng thái đã thay đổi.',
    );
  });

  test('encodes a JPEG of at most 1600 pixels on its longest edge', () {
    final input = img.encodePng(img.Image(width: 800, height: 2000));
    final bytes = encodeIncidentPhoto(Uint8List.fromList(input));
    expect(bytes.take(3), [0xff, 0xd8, 0xff]);
    expect(bytes.skip(bytes.length - 2), [0xff, 0xd9]);
    final jpeg = img.decodeJpg(bytes)!;
    expect(jpeg.height, 1600);
    expect(jpeg.width, 640);
  });

  testWidgets('a reason is required before submitting an arrival', (
    tester,
  ) async {
    ({String reason, String notes})? result;
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: Builder(
            builder: (context) => TextButton(
              onPressed: () async => result = await askIncidentReason(
                context,
                title: 'Xác nhận đến nơi',
                reasons: onSiteManualReasonLabels,
                action: 'Gửi xác nhận',
              ),
              child: const Text('Mở'),
            ),
          ),
        ),
      ),
    );
    await tester.tap(find.text('Mở'));
    await tester.pumpAndSettle();
    expect(
      tester
          .widget<FilledButton>(
            find.widgetWithText(FilledButton, 'Gửi xác nhận'),
          )
          .onPressed,
      isNull,
    );
    await tester.tap(find.byType(DropdownButtonFormField<String>));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Ngược sáng').last);
    await tester.pumpAndSettle();
    await tester.tap(find.text('Gửi xác nhận'));
    await tester.pumpAndSettle();
    expect(result?.reason, 'BACKLIGHT');
  });
}
