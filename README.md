# CRM Ji – Modular CRM Platform

Implementation of `Modular_CRM_Software_Requirements_Specification.docx` (Java + Spring Boot, React + TypeScript, PostgreSQL).
This increment delivers **Phase 0 (foundation) and the core of Phase 1 (lead-to-opportunity)** as a thin, tested vertical slice,
as the SRS recommends (Appendix A).

```
crm-backend/        Spring Boot modular monolith (Maven)           crm-database/   Flyway migrations, bootstrap SQL
CRM-Ji-React-App/   Web UI (React 18, TS, Ant Design, TanStack)    crm-deployment/ scripts, Dockerfile, compose template
crm-tests/          smoke script, Postman collection + Newman      crm-documentation/  architecture, traceability, operations, OpenAPI
CRM-Ji-Mobile-App/  (Flutter app: tasks offline, leads, tickets)            CRM-Ji-Desktop-App/ (empty, from an earlier, different requirement)
```

## Run it
```powershell
powershell -File crm-deployment\scripts\start-backend.ps1     # http://localhost:8095  (Swagger: /api/v1/docs)
powershell -File crm-deployment\scripts\start-web.ps1         # http://localhost:5173  -> "Create organization"
```
PostgreSQL 18 is already running locally; database `crm` and roles were created by `crm-database\scripts\00_bootstrap.sql` (setup details in `crm-documentation\operations\OPERATIONS.md`).

## What works today
Tenant registration and provisioning · users, invitations, roles and 29 permissions · organization, branches, departments, rules ·
leads (scoring, duplicate flagging, qualify / disqualify / reopen, round-robin assignment, duplicate-safe conversion) · accounts · contacts ·
configurable pipelines with stage rules and a Kanban board · opportunities (stage history, won / lost, forecast) · tasks and activities ·
products, price books and quotations with tenant-configurable multi-step approval (approver inbox, recall, revise, audit) ·
marketing: campaigns, costs, segments, consent-aware sending (recorded by default, SMTP delivery when configured), e-mail templates, public web forms with attribution, unsubscribe, performance report ·
helpdesk: tickets with categories, queues, internal notes, attachments, auto-assignment, SLA clocks that follow support hours and pauses, escalation monitor, feedback, support dashboard ·
AI assistant (off by default, rule-based unless a model is configured): record summaries, next steps and e-mail drafts that only read what you may see, knowledge Q&A over approved articles with citations, explained and evaluated lead scores, usage log ·
mobile app (Flutter): tasks editable offline with safe retries and explicit conflict resolution, cached read-only leads, online tickets, encrypted on-device cache, sign-out erases the device ·
documents (type and content checks, versions, permission-scoped download) · role-scoped sales dashboard · global search · audit trail ·
transactional outbox with idempotent consumers · backup / restore check.

## Verified
* `mvn test` → 89 tests pass (67 API integration tests, 22 unit tests for the business-hours calendar) (tenant isolation incl. raw SQL under Row-Level Security, authorization, lead / opportunity flows, outbox outage and duplicate delivery, documents).
* Newman: Postman collection, 114 requests / 171 assertions pass against the running server.
* Playwright (real Chromium, `crm-tests/e2e`): 9 browser journeys pass (quotation approval, approval-rule settings, ticket lifecycle, helpdesk settings, marketing with a public form, AI assistant, the Flutter app built for the web) with no console errors - register, create a lead, field validation, qualify, convert, drag the deal on the Kanban board (stage rule refusal, edit, move), dashboard, search, auto-created follow-up task, users / audit / settings screens, sign-out; and a restricted user cannot see or open admin pages.
* `restore-test.ps1` passes. Web app type-checks and builds.

## Not yet done (see `crm-documentation\srs\TRACEABILITY.md` for the line-by-line status)
Customer portal, e-mail-to-ticket, e-mail notifications, Flowable, OpenSearch, RabbitMQ, Keycloak, a real language model and embeddings for the AI module, MFA, Android / iOS device runs of the Flutter app.
The Docker Compose file is a template that has **not** been run (Docker is not installed here). The browser tests cover the main journey only - the Documents upload screen, role editor, pipeline settings and the "lost" dialog have not been clicked through.
