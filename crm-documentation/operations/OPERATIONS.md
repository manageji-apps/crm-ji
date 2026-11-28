# Operations guide (local / on-premises, Essential profile)

## Components and ports
| Component | Where | Port |
|---|---|---|
| PostgreSQL 18 (service `postgresql-x64-18`) | `C:\DevTools\PostgreSQL\18` | 5432 |
| CRM backend (Spring Boot) | `crm-backend` | 8095 (8080 is used by something else on this machine) |
| Web app (Vite dev server) | `CRM-Ji-React-App` | 5173 |
| Swagger UI / OpenAPI | `/api/v1/docs`, `/api/v1/openapi` | 8095 |

## First-time setup
1. `powershell -File crm-deployment\scripts\setup-database.ps1` – creates roles `crm_owner` (migrations, owns the tables) and `crm_app`
   (runtime, **no** BYPASSRLS), databases `crm` and `crm_test`, extensions. Defaults are *local-development* passwords from `crm-database\scripts\00_bootstrap.sql` – change them for any shared environment.
2. `powershell -File crm-deployment\scripts\start-backend.ps1` – builds the jar and starts it. Flyway applies `crm-database\migrations\V*.sql` on startup.
3. `powershell -File crm-deployment\scripts\start-web.ps1` – then open http://localhost:5173 → **Create organization**.
4. `crm-deployment\scripts\stop.ps1` stops both.

## Configuration (environment variables)
`CRM_DB_URL`, `CRM_DB_APP_USER/PASSWORD`, `CRM_DB_OWNER_USER/PASSWORD`, `CRM_JWT_SECRET` (≥ 32 bytes; **must** be set outside development),
`CRM_PORT`, `CRM_CORS_ORIGINS`, `CRM_STORAGE_ROOT`, `CRM_OIDC_ISSUER_URI` (with `crm.auth.mode=oidc`). SLA monitor: `crm.sla.enabled` (default true), `crm.sla.interval-ms` (default 60000).

## Backup and restore (SRS 11.3)
* `crm-deployment\scripts\backup.ps1` – `pg_dump -Fc`, verified with `pg_restore --list`. Also copy `crm-backend\data\objects` (uploaded files).
* `crm-deployment\scripts\restore-test.ps1` – restores the live dump into a scratch database, compares every table's row count (all application schemas, currently 63 tables) and the RLS policies, drops the scratch DB.
  Last result: **passed**. Run it on a schedule; an untested backup is not a backup.
* Not yet configured: WAL archiving / point-in-time recovery, encryption of backups, off-site copy.

## Upgrades
Stop → `backup.ps1` → deploy the new jar → start. Flyway migrations are forward-only and checksummed; never edit an applied `V*.sql`, add a new version instead.

## Health and troubleshooting
`GET /actuator/health` (liveness / readiness). Quotation approval rules and the self-approval switch are under Settings → Quotation approvals; if a quotation cannot be submitted with `NO_APPROVER`, no other active user holds the required role with `quote.approve`. Every response carries `X-Correlation-Id`, which is also stored in the audit trail and logs.
Failed outbox events: `SELECT * FROM integration.outbox_events WHERE status = 'FAILED'` (as `crm_owner`); to replay set `status='PENDING', attempts=0`.
SLA escalations are recorded by a scheduler inside the backend (`SlaMonitor`, every 60 s). If tickets stop escalating check the log for `SLA monitor run failed`; `SELECT * FROM support.due_sla_alerts(50)` (as `crm_owner`) shows what is waiting. Support hours, working days, pause statuses and assignment mode are under Settings → Helpdesk; hours are interpreted in the organization's time zone.
Marketing: unsubscribe links in campaign e-mails are built from `crm.public-base-url` (env `CRM_PUBLIC_BASE_URL`, default `http://localhost:8095`), set it to the address recipients can reach. By default no e-mail is delivered: sends are only recorded (log line `MAIL (not delivered ...)`). To deliver, set `CRM_MAIL_PROVIDER=smtp`, `CRM_MAIL_FROM` (for example `Acme <no-reply@acme.example>`) and the standard Spring settings `SPRING_MAIL_HOST`, `SPRING_MAIL_PORT`, `SPRING_MAIL_USERNAME`, `SPRING_MAIL_PASSWORD`, `SPRING_MAIL_PROPERTIES_MAIL_SMTP_AUTH=true`, `SPRING_MAIL_PROPERTIES_MAIL_SMTP_STARTTLS_ENABLE=true`. Use a domain with SPF / DKIM set up, or messages will land in spam. A refused message shows as FAILED in the campaign activity and is retried by the next send. Mail server health is deliberately not part of `/actuator/health`. The public form endpoint limits each form and client address to `crm.forms.max-per-window` (10) submissions per `crm.forms.window-seconds` (600) in memory; behind a reverse proxy make sure the client address is forwarded correctly, and use a shared limiter in front for several instances. Form keys and unsubscribe tokens are random and unguessable; regenerating a leaked form key means creating a new form.
AI: off for every tenant until an administrator switches it on (AI assistant -> Settings and usage). The server decides the provider with `crm.ai.provider` (env: `CRM_AI_PROVIDER`): `rules` (default, no model, nothing leaves the server), `local-model` (an OpenAI-compatible server you run, for example Ollama at `crm.ai.base-url=http://localhost:11434/v1` with `crm.ai.model=llama3.1`; prompts stay on your servers) or `hosted-model` (same protocol, plus `crm.ai.api-key`; e-mail addresses and long numbers are removed from free text first, names are not). `crm.ai.timeout-seconds` (30) bounds each call, and if the model fails the feature falls back to rule-based output. The usage log (`ai.requests`) stores no prompts or answers. The default configuration has never been run against a real model.
Mobile app: see `CRM-Ji-Mobile-App/README.md`. The server only needs the normal API (`/api/v1/sync/*`); phones must reach it over HTTPS in production. The browser build is served on `http://localhost:3000` in tests, an origin already allowed by `CRM_CORS_ORIGINS`; add the real origin for any other web deployment. Offline operation ids are kept in `sync.applied_ops` (one small row per offline change; rows older than the longest time a phone may stay offline can be trimmed).
Locked login: `UPDATE idp.accounts SET locked_until = NULL WHERE lower(email) = …` (lock lasts 15 min after 5 failures).

## Tests
`cd crm-backend && mvn test` – 89 tests against the separate `crm_test` database (never the working DB).
`cd crm-tests && .\smoke.sh` – quick HTTP journey.  `cd crm-tests\postman && node node_modules\newman\bin\newman.js run CRM-Ji.postman_collection.json -e CRM-Ji.local.postman_environment.json`.
Postman: import `CRM-Ji.postman_collection.json` and the environment file; run the collection top to bottom (it registers a fresh tenant each run).

Browser tests: `cd crm-tests\e2e; $env:PLAYWRIGHT_BROWSERS_PATH="$PWD\browsers"; node node_modules\@playwright\test\cli.js test` (needs backend :8095 and web :5173 running; Chromium is already installed under `crm-tests\e2e\browsers`).
