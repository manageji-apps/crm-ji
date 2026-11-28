# Traceability: SRS acceptance criteria → implementation → evidence

Source: `Modular_CRM_Software_Requirements_Specification.docx`, section 15 (the numbering 15–34 in the document is a list
rendering artefact; here the 20 criteria are numbered AC-1 … AC-20 in document order).

Status words are literal: **Done** = implemented and covered by an automated test that passes; **Partial** = part of the
criterion works, the gap is stated; **Not started** = nothing exists yet.

| AC | Criterion | Status | Evidence / gap |
|---|---|---|---|
| 1 | Tenant admin can create an organization and configure basic settings | Done | `POST /auth/register-tenant`, `PATCH /organizations/current`, `PUT /settings`, branches / departments / lead sources. `SalesFlowTest.organizationAndSettingsAreConfigurable` |
| 2 | Admin can invite a user and assign a role | Done | `POST /users/invite`, `PUT /users/{id}/roles`, custom roles. `SecurityTest.usersAndRolesAreManagedSafely`. The invitation code is returned to the admin; **e-mail delivery is not built** |
| 3 | Permissions restrict unauthorized modules and records | Done | RBAC (29 permissions) + owner-scoped record access (`<module>.all`). `SecurityTest.missingPermissionIsForbiddenAndAudited`, `.recordLevelAccessLimitsUsersToTheirOwnRecords` |
| 4 | Sales user can create, edit, qualify and convert a lead | Done | `SalesFlowTest.leadIsCreatedScoredEditedQualifiedAndConvertedWithoutDuplicates` |
| 5 | Conversion creates/links the correct account, contact, opportunity without duplicates | Done | Existing account (name) and contact (e-mail / phone) are reused; repeat conversion refused; row lock serialises concurrent conversions. Same test |
| 6 | Sales user can create an opportunity and move it through configured stages | Done | Stage rules, probability, won / lost reasons, history. `SalesFlowTest.opportunityMovesThroughConfiguredStagesWithRules`, `.pipelinesAreConfigurableByTenantAdministrators` |
| 7 | Users can create, assign, complete and review tasks | Done | `SalesFlowTest.tasksCanBeCreatedAssignedCompletedAndReviewed` |
| 8 | Administrator can configure a lead assignment workflow | Partial | Tenant setting: round-robin or manual, follow-up and response timers (`EventsAndDocumentsTest.roundRobinAssignment…`). **No visual workflow designer / Flowable / territory rules yet** (Phase 2) |
| 9 | Quotation approval follows tenant-configured rules and records the decision | Done (core) | Products, price books, quotations with server-side totals, tenant-editable approval rules (conditions + ordered approver roles), sequential steps, approver inbox, reject-with-reason, recall, revise, send/accept/decline. `QuotationTest` (13 tests, two of the controls verified by mutation), Playwright `quotation.spec.ts`, Newman folder 5a. **Not built:** PDF / e-mail of the quotation ("send" only records it), currency conversion in thresholds (rules compare in the quotation's own currency), quotation expiry job, approval delegation / escalation timers, approval by named user (roles only) |
| 10 | Authorized user can search CRM entities and receives only permitted results | Partial | `GET /search` over leads, accounts, contacts, opportunities, limited by permission and ownership; no cross-tenant leakage (`TenantIsolationTest`). PostgreSQL trigram search; **OpenSearch, ticket / document / message search not built** |
| 11 | User can upload and retrieve a document according to permissions | Done | `EventsAndDocumentsTest.documentsAreUploaded…`, `.dangerousOrMislabelledFilesAreRejected`. Local object store; **MinIO adapter and ClamAV scanning not built** (EICAR check only) |
| 12 | Manager can view a role-scoped sales dashboard | Done | `GET /analytics/dashboards/sales`; `SecurityTest.recordLevelAccess…` |
| 13 | Automated tests prove cross-tenant data cannot be read or modified | Done | `TenantIsolationTest` (API, direct SQL under Row-Level Security, composite foreign keys, client-supplied tenant id) |
| 14 | Unauthorized API calls are rejected and logged | Done | 401 (`AUTH_REJECTED`) and 403 (`ACCESS_DENIED`) are written to the audit trail. `SecurityTest` |
| 15 | RabbitMQ outage and recovery do not silently lose committed outbox events | Partial | Transactional outbox, back-off, parking as FAILED, recovery verified with a simulated broker (`EventsAndDocumentsTest.outboxKeepsEvents…`). **RabbitMQ itself is not installed or wired**; the `EventPublisher` interface is the seam |
| 16 | Consumers safely handle duplicate event delivery | Done | `processed_events` guard. `EventsAndDocumentsTest.consumersHandleDuplicateDelivery…` |
| 17 | Backup can be restored in a documented test environment | Done (logical) | `crm-deployment/scripts/restore-test.ps1` dumps, restores into a scratch DB and compares every table (32) and the RLS policies. **WAL / PITR not configured**; object-store files are copied separately |
| 18 | On-premises installation completes using documented procedures | Partial | Windows scripts + `OPERATIONS.md` work on this machine. **The Docker Compose file has never been run** (Docker not installed) |
| 19 | SaaS provisioning creates isolated tenant configuration and entitlements | Partial | Provisioning creates tenant, roles, pipeline, rules, `tenant_modules`. **Module entitlements are stored but not enforced on endpoints; no billing / plans** |
| 20 | Audit history can trace critical record changes and approvals | Done | Before/after diffs, actor, correlation id, append-only (trigger + privileges). `TenantIsolationTest.auditTrailIsAppendOnly…`. Quotation submit / step decision / reject / recall / revise / send and approval-rule changes are audited (`QuotationTest`) |

## Not in this increment (SRS phases still open)

Phase 2: RabbitMQ adapter, Keycloak (the built-in identity provider is used instead, see ARCHITECTURE.md), Flowable, OpenSearch,
notifications / e-mail. Phase 3 (open): e-mail and calendar integration. (Products, price books, quotations with approvals, and support / helpdesk / SLA are done, see the section below.)
Phase 4 (open): Superset (the built-in report builder, custom fields and chat now exist, see the Enterprise section). (Marketing and campaigns are done, see the section below.) Phase 5 (partly done): the AI gateway, knowledge Q&A, lead-score explanation and evaluation, and record assistance are done, see the section below. **Still open: semantic search with embeddings (pgvector is not installed), a real language model has never been connected, natural-language report requests, meeting summaries, a trained lead-scoring model, formal hallucination / prompt-injection evaluation suites.**
Phase 6 (partly done): the Flutter app and offline sync for tasks are done, see the section below. **Still open: licensing, monitoring stack, iOS / Android store builds, push notifications.**

## Helpdesk (SRS 5.10, 8.6; Phase 3 exit "lead-to-quotation plus support workflow")

No numbered acceptance criterion covers it, so this table tracks the 5.10 requirements directly.

| Requirement | Status | Evidence / gap |
|---|---|---|
| Create tickets from CRM, portal, e-mail or API | Partial | CRM / API / phone entry works (`channel` is recorded). **No customer portal and no e-mail-to-ticket** |
| Classify by category, priority, status, product, customer | Done | `TicketTest`; categories, queues, SLA policies are tenant-configured |
| Assign to agents and queues; comments, attachments, internal notes | Done | Least-loaded auto-assignment or manual take / assign (`TicketTest`); attachments reuse the document store and follow ticket access. Queues are labels: **no queue membership or routing rules** |
| SLA response / resolution targets, business hours, pauses, escalation | Done (core) | Tenant support hours and working days, per-priority policies, pause only in configured statuses with a mandatory reason, escalation monitor (`BusinessCalendarTest`, `TicketTest`). **Not built:** public holidays, per-customer / per-product SLAs, multi-level escalation chains beyond warning and breach, e-mail notification (escalations create tasks for the assignee / support managers instead) |
| Capture resolution, closure reason, feedback, service history | Done | Resolution text, closure reason, one rating per ticket, status history, pause records |
| Support dashboard | Done | `GET /analytics/dashboards/support`, role-scoped (`TicketTest`) |
| `ticket.created`, `ticket.escalated`, `ticket.resolved` events | Done | Transactional outbox; auto-assignment is an idempotent consumer |
| Global search over tickets | Done | `GET /search` (PostgreSQL trigram, scoped by ticket access) |

## Marketing and campaigns (SRS 5.9, 12; Phase 4)

No numbered acceptance criterion covers it, so this table tracks the 5.9 requirements directly.

| Requirement | Status | Evidence / gap |
|---|---|---|
| Campaigns with channel, dates, budget, owner, members | Done | `MarketingTest.campaignLifecycleAndValidation`; Draft -> Active -> Completed / Cancelled, a finished campaign is closed, e-mail campaigns need a template to start |
| Target segments | Done (core) | Leads or contacts by a small closed set of criteria (status, rating, score, source, tag, city), preview shows who can and cannot be e-mailed (`MarketingTest.segmentsTargetPeopleAndShowConsent`). **Segments are evaluated on demand, there are no saved dynamic lists, no AND / OR builder** |
| Campaign members | Done | Manual add or from the segment, one membership per person, tenant-checked (`MarketingTest`, tenant isolation test) |
| Respect consent and opt-out | Done | Consent is read from the live lead / contact record at send time, so withdrawn consent and opt-outs win; every skip is logged with a reason; the unsubscribe link in every e-mail opts the person out everywhere (`MarketingTest.sendingRespects…`, `unsubscribeLink…`) |
| Basic e-mail templates, scheduled campaign workflows | Partial | Templates with merge fields; a template must contain the unsubscribe link to be sent. **Delivery is optional and off by default**: with `crm.mail.provider=smtp` the SMTP adapter hands each message (with a List-Unsubscribe header) to the configured mail server; a refused message is logged as FAILED, never counted as sent, and retried by the next send (`SmtpMailProviderTest`, `MarketingDeliveryTest`, against a stand-in SMTP server only: **never tested against a real mail server, no bounce / complaint handling, no sending-rate limits, sending runs inside the request**). With the default `log` provider the API / screens say `delivered: false`. **No scheduling and no multi-step automation** (send is a button) |
| Web forms and landing pages with validation, consent, spam protection | Done (core) | Public form page `/f/{key}` and API `POST /public/forms/{key}/submissions`: explicit consent required, validation, honeypot, per-form-and-address rate limit, a lead is created with consent time, campaign and source (`MarketingTest.webForm…`, `formSubmissionsAreRateLimited…`, Playwright). **No CAPTCHA, the rate limiter is in memory (per instance), the landing page is one fixed layout (no page builder)** |
| Capture responses, attribute leads to campaigns and sources | Done | Form submissions become RESPONDED members; leads carry `campaign_id` (a real tenant-safe reference); responses can also be marked by hand. **No click or open tracking** |
| Report cost, responses, qualified leads, opportunity contribution | Done | `GET /campaigns/{id}/performance` and `/analytics/dashboards/marketing`: members, sent, responded, leads, qualified, converted, won deals and value, spend, cost per lead, ROI (`MarketingTest.performance…`). Opportunity contribution counts deals converted from the campaign's leads (first-touch attribution only). **Amounts are not currency-converted** |
| `campaign.sent`, `campaign.responded`, `lead.created` events | Done | Transactional outbox; form leads go through the normal lead-assignment consumer |

Access: `campaign.read / write / delete / send`. Marketing users hold all four, sales managers and analysts read. Sending is a separate permission because it is
outward-facing. Campaign data is tenant-wide (not owner-scoped), and a marketer can target every lead and contact in the tenant, as the SRS role description implies.

## AI assistance (SRS 5.16, 9.2; Phase 5)

No numbered acceptance criterion covers it, so this table tracks 5.16 and 9.2 directly. **No language model was available here: the default provider is a transparent rules engine and every answer says so. The model path is tested only against a stand-in HTTP server (`AiGatewayTest`), never against a real Ollama, vLLM or hosted model, so answer quality is unmeasured.**

| Requirement | Status | Evidence / gap |
|---|---|---|
| Provider abstraction: local and hosted models swappable without changing CRM modules | Done (seam), untested with a real model | `AiProvider` + `AiGateway`; `crm.ai.provider` = `rules` (default), `local-model`, `hosted-model`, any OpenAI-compatible server (Ollama, vLLM). Request shape, key header, failure, empty and over-long answers tested against a stand-in server |
| Record summaries, suggested next actions, e-mail drafting | Done (rule-based by default) | `AiTest.summaries…`, `emailDrafts…`. Leads, opportunities, accounts and tickets can be summarised and given next steps, leads and tickets can get a draft. Output is advice (`requiresConfirmation`, `sent:false`): nothing writes to a record or sends anything. **Meeting summaries are not built** |
| Knowledge Q&A with RAG over approved articles | Done (keyword retrieval) | Articles are drafted, approved by a separate permission (`knowledge.approve`), and editing an approved article returns it to draft. Answers cite the retrieved articles, and say so when nothing matches (`AiTest.knowledgeAnswers…`). **Retrieval is PostgreSQL full-text search, not embeddings; articles are tenant-wide, there is no per-article audience; contracts and manuals are not indexed** |
| Enforce the requesting user's permissions during retrieval; output must not expand permissions | Done | The assistant reads records through the same visibility checks as the API: an out-of-scope lead is a 404, a role without the record permission gets 403 (`AiTest.summaries…`). Internal ticket notes are left out of customer-facing drafts. Tenants are isolated (`AiTest.knowledgeIsIsolated…`) |
| Validate structured outputs; confirmation for consequential actions | Done | Model suggestions are used only if they are a short, well-formed JSON list with known priorities, otherwise rule output is shown (`AiGatewayTest.modelSuggestions…`). No AI endpoint performs an action |
| Redact sensitive data before model calls; minimise personal data | Partial | Fact lines never include e-mail or phone; for a hosted model, e-mail addresses and long numbers in free text are also removed and counted (`AiGatewayTest`). **Names and addresses written in prose are not detected**; the per-tenant switch (off by default) and the local-model option are the real controls |
| Prompt-injection resilience | Partial | Data is wrapped as untrusted facts with a guard instruction; model output is never executed and citations come from the server, not the model; an article that tries to instruct the assistant is only quoted (`AiTest`). **Not measured against a real model, no adversarial test set** |
| Lead scoring only after validation and evaluation | Done (rules), no trained model | The score is explained factor by factor, and `GET /ai/lead-scoring/evaluation` compares it with real outcomes (conversion by band, AUC) and returns NOT_ENOUGH_DATA, USEFUL or WEAK (`AiTest.leadScore…`). **There is no machine-learned model and the weights are fixed, not per tenant** |
| Evaluate quality, latency, cost, privacy before enabling for customers | Partial | Per-call log without content: provider, model, latency, redactions, outcome (`GET /ai/usage`, admin only, append-only for the application). **No cost accounting (no token counts), no hallucination-rate evaluation** |
| Optional capability | Done | Off until an administrator switches it on (audited); switching off takes effect at once |

Access: `ai.use` (everyone who works records), `ai.admin` (administrators), `knowledge.read / write / delete / approve` (support managers approve).

## Mobile and offline (SRS 5.18; Phase 6)

No numbered acceptance criterion covers it, so this table tracks 5.18 directly. The SRS itself says not to enable offline edits for every entity at once, so the scope is: **own tasks editable offline; leads cached read-only; tickets online only.** **The app has been verified through unit / widget tests, one live test against the real backend and the web build in Chromium. The Android debug APK compiles, but the app has never been run on an Android or iOS device or emulator** (none installed, no Mac), and the Windows desktop build fails here because the Visual Studio ATL component is missing.

| Requirement | Status | Evidence / gap |
|---|---|---|
| Responsive mobile access and Flutter application | Partial | Flutter app `CRM-Ji-Mobile-App`: sign-in, tasks, leads, tickets (online), account. Web build verified in Chromium (`crm-tests/e2e/mobile.spec.ts`); **no device run, no store build, no push notifications, no biometric unlock** |
| Cache selected records and tasks securely for offline use | Done (for tasks and leads) | AES-256-GCM file, key in the platform secure store, damaged / tampered / keyless data is detected and reported (`vault_test.dart`). On the web build the store is browser storage, weaker than a phone Keystore |
| Queue offline changes and synchronise when connectivity returns | Done (tasks) | One queued change per task, sent one at a time; on-device edits merged; queue survives restarts (`sync_engine_test.dart`, `ui_test.dart`). **Sync only runs while the app is open** (every minute, on resume, manual) |
| Retried uploads must not apply twice | Done | Client operation ids remembered by the server (`sync.applied_ops`): `SyncTest.offlineChangesAreApplied…`, and the live test drops a real answer and retries. A live test found and fixed a bug where a replayed answer used a different date format from the live one |
| Resolve conflicts with version checks and explicit policy; never silently overwrite | Done (per task) | Stale version -> CONFLICT with the server record, nothing applied; the user picks "keep mine" (a new operation on the version just seen) or "use the server's" (`SyncTest.aChangeMadeOnAStaleVersion…`, `ui_test.dart`, live test). Completing an already completed task is harmless. **No field-by-field merge** |
| Rejected changes are not lost silently | Done | Refusals (validation, other user's task, bad type) are final, remembered, shown to the user until dismissed (`SyncTest.invalidOrForbidden…`) |
| Device logout, local data expiry, secure storage | Done | Sign-out erases cache, queue and key and warns about unsent changes; cache not refreshed within the server's retention period (7 days) is dropped on start while unsent work is kept; another user's data is destroyed, never shown (`sync_engine_test.dart`, `ui_test.dart`, Playwright). **Remote wipe of a lost device is not built; tokens are revoked only by signing out or an administrator deactivating the user** |
| Permissions and tenant isolation apply to mobile | Done | Each change goes through the same service as the online API; pull returns only the caller's own tasks and the leads they may see; a user without lead access gets no leads on the device (`SyncTest.pullGives…`, live test with a second tenant) |

Access: no new permissions; `activity.read / write`, `lead.read`, `ticket.read` decide the tabs and what the server accepts.

## Verification not yet done

* The React UI and the Flutter web build are covered by nine Playwright journeys (`crm-tests/e2e`: main sales flow, a restricted user, the quotation approval journey across three users, approval-rule settings, the ticket lifecycle, helpdesk settings and permissions, the marketing journey including the public form, the AI assistant journey, the mobile app journey). The Documents upload screen, role / permission editor, pipeline settings and the "close as lost" dialog were **not** clicked through, nor were the Products / price-book screens, the ticket attachment upload, assigning a ticket from the UI, the campaign edit dialog (campaigns were created and run through the UI), or editing / archiving a knowledge article in the UI (creating and approving was clicked through).
* Load, performance and penetration tests; dependency / SAST scanning.
* Concurrency tests for double conversion and for two approvers deciding the same step at once (row locks are in place, the races themselves are not tested; only sequential double-approval is).

## Enterprise CRM specification (`Enterprise CRM Software.docx`), increment V9

The enterprise document lists 25 modules. Most were already covered by the earlier SRS build; V9 (`V9__enterprise_modules.sql`, package `enterprise`) adds the missing ones.
Verified by `EnterpriseTest` (14 tests; backend total 103), the Playwright journey `enterprise.spec.ts`, the restore check (84 tables, 81 RLS policies) and, for the phone app, `flutter analyze` plus the existing 27 tests. **The new mobile screens (`lib/ui/more.dart`) have no tests of their own and were never run on a device.**

| # | Module (spec section) | Status | What exists / gap |
|---|---|---|---|
| 1-3 | Leads, Accounts, Contacts (2-4) | Done earlier; extended | Territory on leads and accounts, accounts allocated to a territory by city / state, tenant-defined **custom fields** (typed, required, select options, unknown keys rejected). **Not built:** WhatsApp / social / OCR business-card capture, enrichment, parent-child account roll-ups, relationship maps |
| 4 | Opportunities (5) | Done earlier | Pipelines, stages, rules. Funnel and forecast in the executive dashboard. **Not built:** opportunity splitting, deal teams |
| 5 | Sales management (6) | Done (core) | **Sales targets** (user / team / territory / partner; revenue, quantity, conversion) with attainment computed from won deals. **Sales orders** (draft, confirmed, fulfilled, cancelled; from an accepted quotation; amendments blocked once closed). **Contracts** (review, approval by someone other than the owner, signature record, activation, amendment creates a new version, renewal as the next version, expiry notice task, automatic expiry). **Not built:** commissions / incentives, PDF generation, e-signature provider, quotation e-mail |
| 6 | Activities, calendar (7) | Done (core) | Tasks existed. **Calendar events** with recurrence expansion, team-shared events, invitees, minutes and recording link. **Not built:** Google / Outlook sync, invitations by e-mail, task dependencies |
| 7 | Marketing (8) | Done earlier | See the marketing section. |
| 8-9 | Service, Helpdesk (9, 10) | Done earlier | See the helpdesk section. |
| 10 | Communication hub (11) | Partial | **Chat**: public / private channels, direct messages, record-attached conversations that follow the record's visibility, replies, @mentions with notifications, reactions, pinning, edit and delete with kept history, message search, unread counts, retention. **In-app notifications.** **Not built:** typing / presence, voice notes, e-mail sync (IMAP / Microsoft 365 / Gmail), WhatsApp, SMS, live chat, WebSocket push (the web app polls) |
| 11 | Workflow engine (12) | Partial | **Automation rules**: trigger event + conditions + one action (create task, notify, tag, assign), versioned, run history, dry-run, once per event, no loops. **Not built:** BPMN designer / Flowable, gateways, timers, sub-processes, webhooks and REST-call actions, SMS / WhatsApp actions, delegated approval |
| 12 | Document management (17) | Partial | Existing upload store. **Not built:** folders, versions, previews, retention, OCR |
| 13 | Products and pricing (18) | Partial | Products and price books existed. **Not built:** variants, bundles, volume pricing, multi-currency conversion |
| 14 | Contracts (6) | See 5 | |
| 15 | Analytics and BI (13) | Partial | **Executive dashboard** (pipeline, weighted forecast, win rate, deal size, cycle, funnel, forecast by month, sales by person, lead sources and ageing, MRR / ARR, contracts, orders). **Report builder**: module, group-by (with date buckets), COUNT / SUM / AVG / MIN / MAX, filters, saved and shared reports, CSV export (formula-injection safe, audited), record-level scoping. **Not built:** drag-and-drop dashboard designer, Superset, scheduled reports, most chart types (bars only), cohort / what-if analysis |
| 16 | AI (14) | Partial | Earlier gateway. The report runner is the controlled query interface a natural-language assistant should call; **no natural-language-to-report step exists, and no real model has been connected** |
| 17 | Customer portal (21) | Done in V10 (core) | See the V10 section. |
| 18 | Partners (19) | Done (core) | Partners with type, status flow (verify before activation), tier, commission %, target, territory; **deal registration** with protection period and channel-conflict refusal. **Not built:** partner portal, partner-specific pricing, commission calculation |
| 19 | Territories (20) | Done (core) | Hierarchy, cities / states, manager, revenue target, won revenue, automatic account allocation. **Not built:** lead allocation by territory, route planning |
| 20 | Knowledge base (22) | Done earlier | Approval workflow and keyword Q&A. **Not built:** ratings, versions, customer-facing KB |
| 21 | Calendar (21) | See 6 | |
| 22 | Subscriptions (23) | Done (core) | Plans, billing period, renewal date, MRR / ARR, churn, upgrade / downgrade tracking, cancellation with reason, **renewal opportunity created automatically** 30 days before the renewal date. **Not built:** usage data, payment integration |
| 23 | Integrations (24) | Done in V10 (core) | API keys and signed webhooks, see the V10 section. **ERP adapters not built** |
| 24 | Administration (25) | Partial | Earlier tenancy, roles, audit; MFA in V10. **Not built:** a browser SSO sign-in flow (the API validates Keycloak / OIDC tokens when `crm.auth.mode=oidc`, but that path was never exercised end to end), data-retention policies, per-tenant branding |
| 25 | Mobile (26) | Partial | Earlier tasks / leads / tickets offline. **New, online only:** calendar agenda, chat, notifications, field-visit check-in / check-out. **Not built:** GPS (coordinates are typed in), camera business-card scan, voice notes, biometrics, push notifications, offline visits |
| - | Field sales (20) | Done (core) | **Visits**: plan, check in / out with coordinates taken only at that moment, notes, expense, independent verification. **Not built:** photos, route optimisation, background tracking (deliberately not built) |
| - | Document templates (16.3) | Done (core) | `{{customer.name}}`-style placeholders and `{{#if}}` blocks resolved from records the caller may read; HTML-escaped, unresolved placeholders reported, no code execution. **Not built:** the rich editor / block designer, PDF / DOCX export |
| - | Search (15) | Partial | Global search now includes contracts, orders, partners; saved searches; chat search. **Not built:** OpenSearch, fuzzy, semantic, facets |

Permissions added: `order.*`, `contract.*`, `target.*`, `territory.*`, `partner.*`, `subscription.*`, `calendar.*`, `visit.*` (each with `.all` where records are owner-scoped), `chat.use` / `chat.admin`, `automation.read / write`, `template.read / write`, `report.write`, `customfield.write`.
Background work: `EnterpriseMonitor` (every 15 minutes) issues contract notices, expires ended contracts and creates renewal opportunities; it only reads cross-tenant identifiers through the `sales.due_renewals` function.

## Gap closure, increment V10 (`V10__integrations_portal_security.sql`)

Verified by 11 new backend tests (`IntegrationsTest` 4, `MfaTest` 1, `PortalTest` 2, `ChannelsAndFeedTest` 4; backend total 114, all passing), two Playwright journeys (`portal.spec.ts`: portal invitation, customer ticket, quotation signature, API key screen, two-step sign-in), the earlier journeys, `tsc` / `vite build`, `flutter analyze` and 28 Flutter tests (one new, for the second sign-in step).

| Gap from V9 | Status | What exists / what is still missing |
|---|---|---|
| Integrations: API keys | Done | `X-API-Key: crmk_<prefix>_<secret>`; only a SHA-256 hash is stored and the key is shown once; permissions limited to what the creator holds, never `tenant.admin` or `integration.manage`; expiry, revoke, last-used; keys cannot call `/auth`, `/integration` or `/portal`. |
| Integrations: webhooks | Done | Per-event or wildcard subscriptions; JSON body signed `X-CRM-Signature: t=<unix>,v1=<HMAC-SHA256(t.body)>`; queued per event once (idempotent), retried with back-off (up to 6 attempts), switched off after 25 consecutive failures; delivery log, test ping, resend. https only and internal / private addresses refused (SSRF), re-checked at send time; redirects not followed. `crm.webhooks.allow-private=true` exists for development only. **Signing secrets are stored in the database in clear (needed to sign); at-rest encryption is not built.** |
| Integrations: ERP adapters | **Not built** | `erp_reference` on orders is still a plain text field. |
| Multi-factor authentication | Done | TOTP (RFC 6238) with a QR code, 8 single-use hashed recovery codes, replay protection per time step, a 5-attempt login challenge, disabling needs password and code (and ends all sessions). Verified against an independent TOTP implementation. **Not built:** forcing MFA by policy per tenant or role, WebAuthn / SMS codes. |
| Single sign-on | **Not built** as a user flow | Token validation against an OIDC issuer exists in the backend configuration; there is no SAML, no OIDC login button, and it was never tested against a real identity provider. |
| Customer portal | Done (core) | Separate customer identity (`portal.users`, invited from a contact, one per contact), fixed `portal.access` permission, allowed only on `/portal/**` and `/auth/**`. Customers see only their own company: tickets (create, reply, rate; internal notes and staff names hidden; reopen on reply), sent / accepted / declined quotations (accept with typed name and drawn signature, or decline with a reason), approved and signed contracts (sign), orders, PDF downloads. Staff invite and deactivate (`portal.manage`); deactivation takes effect immediately. **Not built:** invitation e-mail (the code is shown to staff), knowledge-base access, document uploads by customers, payments, custom branding, partner portal. |
| PDF output | Done (core) | Quotation, contract, sales order and any rendered template as PDF (OpenPDF; no HTML engine, no remote fetches). **Limits:** built-in Latin-1 font only: other scripts print as `?`; no letterhead / logo designer. |
| E-signature | Done as a *simple* electronic signature | Typed name, optional drawn image (PNG / JPEG, magic bytes checked, 200 KB), SHA-256 of the exact signed text, time, IP, user agent and consent wording; append-only table (database privileges removed); staff and customers; the contract screen and PDF show whether it changed after signing. **Not a qualified or certificate-based signature, no third-party provider, no multi-party signing order or reminders.** |
| E-mail / SMS / WhatsApp | Partial | Contact messaging with history, opt-out enforcement (contact flag and STOP replies), rate limit, inbound endpoint for provider webhooks (API key). SMS and WhatsApp need an HTTP gateway adapter (`crm.channels.provider=http`) that you must supply; **no provider (Twilio, Meta WhatsApp Cloud etc.) was integrated or tested against a live service**, and the default records messages without sending. E-mail uses the existing SMTP provider (tested earlier). **Not built:** mailbox sync (IMAP / Gmail / Microsoft 365), WhatsApp templates and sessions. |
| Google / Outlook calendar | Partial (one way) | A private subscription link (iCalendar) that Google, Outlook and Apple calendars poll, with correct escaping and folding; regenerating the link kills the old one. **Not built:** two-way sync, invitations by e-mail. |
| Charts | Done (basic) | Report builder can show a bar, line or pie chart (SVG, no dependency, hover values, accessible label, table beside it). **Not built:** funnel / KPI / stacked charts, dashboard designer. |
| BPMN designer | **Not built** | Automation rules (V9) remain the workflow mechanism. |
| OpenSearch | **Not built** | PostgreSQL trigram search only. |
| Real language model | Not connected here | The gateway already supports local or hosted OpenAI-compatible models (`crm.ai.provider`, tested against a fake server); **none has been run against a real model** in this environment. |

Permissions added: `integration.manage`, `portal.manage`, `channel.read`, `channel.send` (and the system-only `portal.access`, which no role contains).
Not clicked through in a browser: webhook delivery log dialog, the Messages screen, the PDF buttons on Quotations / Sales orders / Contracts (PDF output itself is tested at the API), the calendar subscription dialog, and the Security screen (recovery codes, turning MFA off; the sign-in step and "MFA is on" status were).
