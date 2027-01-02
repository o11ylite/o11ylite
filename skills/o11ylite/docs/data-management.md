# Data Management

Clean up noisy fields, metrics, and services. All routes use the Inertia
page protocol (see SKILL.md).

## Services

Services appear when telemetry carries a `service.name`. A misconfigured
service name can create many unwanted services.

### List services

**GET** `/system/data-management`

The `services` prop lists services with `name`, `last_seen_at`,
`metric_count`, and `event_field_count`.

### Delete services

**DELETE** `/system/data-management/services`

```json
{"services": ["bad-service-name"]}
```

Deletes matching rows from the events and metrics tables and removes the
services' metadata and telemetry-catalog rows. Incoming telemetry is not
blocked: if the service keeps sending data, it will be ingested and appear
again.

The route returns `303` to `/system/data-management`. Empty or invalid
request bodies redirect with an error flash message.
