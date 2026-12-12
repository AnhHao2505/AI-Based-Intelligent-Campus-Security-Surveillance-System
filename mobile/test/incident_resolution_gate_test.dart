import 'package:dio/dio.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:guard_mobile_app/core/network/api_client.dart';
import 'package:guard_mobile_app/features/incident/models/incident_action_errors.dart';
import 'package:guard_mobile_app/features/incident/providers/incident_provider.dart';
import 'package:guard_mobile_app/features/incident/services/incident_service.dart';
import 'package:guard_mobile_app/features/incident/services/stomp_service.dart';

void main() {
  test(
    'resolve surfaces the server arrival gate for the requested incident',
    () async {
      final api = ApiClient(tokenReader: () async => null);
      final provider = IncidentProvider(
        incidentService: IncidentService(api),
        stompService: StompService(),
      );
      addTearDown(provider.dispose);
      addTearDown(() => api.dio.close(force: true));

      api.dio.interceptors.add(
        InterceptorsWrapper(
          onRequest: (request, handler) {
            expect(request.uri.path, '/api/incidents/incident-1/resolve');
            expect(request.data, isNot(contains('falseAlarmReason')));
            handler.reject(
              DioException.badResponse(
                statusCode: 409,
                requestOptions: request,
                response: Response(
                  requestOptions: request,
                  statusCode: 409,
                  data: {
                    'httpCode': 409,
                    'errorCode': 'INCIDENT_ONSITE_REQUIRED',
                    'message': 'Chưa ghi nhận đến nơi',
                  },
                ),
              ),
            );
          },
        ),
      );

      expect(
        await provider.resolveIncident(
          incidentId: 'incident-1',
          outcome: 'VERIFIED',
          resolutionCategory: 'REMINDED_DISPERSED',
        ),
        isFalse,
      );
      expect(provider.errorMessage, arrivalRequiredMessage);
    },
  );
}
