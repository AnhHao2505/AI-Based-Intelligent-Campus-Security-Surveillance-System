CREATE INDEX idx_security_incidents_onsite_arrival_due
    ON security_incidents (claimed_at, id)
    WHERE status = 'CLAIMED' AND requires_on_site AND on_site_at IS NULL;
