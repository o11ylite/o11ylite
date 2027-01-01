-- Cached service type enrichment for the Services UI.
-- Derived asynchronously by the telemetry-catalog buffer from observed
-- telemetry evidence; API handlers read these columns only.
ALTER TABLE service_metadata ADD COLUMN service_type TEXT;
--;;
ALTER TABLE service_metadata ADD COLUMN type_source TEXT;
--;;
ALTER TABLE service_metadata ADD COLUMN type_confidence TEXT;
--;;
ALTER TABLE service_metadata ADD COLUMN type_evidence TEXT;
