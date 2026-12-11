-- A new dispatch round can invite the same guard. A guard still has at most one pending offer per incident.
ALTER TABLE incident_dispatch_offers DROP CONSTRAINT uq_incident_dispatch_offers;
CREATE UNIQUE INDEX uq_incident_dispatch_offers_pending
    ON incident_dispatch_offers (incident_id, guard_id) WHERE response IS NULL;

INSERT INTO audit_event_types (target_type, action, module, description)
VALUES ('SECURITY_INCIDENT', 'REVOKE', 'INCIDENT', 'Bảo vệ trả lại sự cố đang tiếp nhận')
ON CONFLICT (target_type, action) DO NOTHING;
