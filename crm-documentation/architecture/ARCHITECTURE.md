# CRM Ji – architecture of this increment (Phase 0 + core of Phase 1)

## Shape
A **modular monolith** (SRS 4.1): one Spring Boot 3.4 / Java 21 application, packages are the module boundaries, one PostgreSQL
database with one schema per module. Modules talk through services and domain events, never through each other's tables.

```
React (Ant Design, TanStack Query, Zustand)  ──/api/v1──▶  Spring Boot
                                                            ├─ security   (JWT resource server, tenant + permission resolution, audited 401/403)
                                                            ├─ auth       (built-in identity provider, tenant provisioning)
                                                            ├─ identity   (users, roles, permissions)      ├─ organization (org, branches, settings)
                                                            ├─ sales      (leads, accounts, contacts, opportunities, pipelines, tasks, workflows)
                                                            ├─ documents  (metadata + object-store port)   ├─ analytics (dashboard, search)
                                                            ├─ integration(outbox, dispatcher, consumers)  └─ audit (append-only trail)
                                                          PostgreSQL 18: schemas platform, organization, identity, idp, sales, documents, integration, audit
```

## Tenant isolation – four independent layers (SRS 6.4)
1. **Identity → tenant**: the tenant is never read from the request. The token's subject is mapped to a CRM user through
   `identity.resolve_subject()` (security-definer); that user's tenant becomes `TenantContext`. A client-supplied `tenantId` is rejected as an unknown field.
2. **Application**: every statement runs on a connection stamped with `app.tenant_id` (`TenantAwareDataSource`, overwritten at every checkout so pooled connections never leak a tenant).
3. **Database RLS**: every tenant table has `tenant_id = platform.current_tenant()` policies for read *and* write; the runtime role `crm_app` has no `BYPASSRLS`. No tenant set ⇒ zero rows (fails closed).
4. **Composite foreign keys** `(x_id, tenant_id) → parent(id, tenant_id)` make a cross-tenant reference impossible even for the schema owner.

Tested at API level, at SQL level under `crm_app`, and at constraint level (`TenantIsolationTest`).

## Authorization (SRS 5.2)
RBAC: 29 permissions grouped into 7 default roles per tenant (+ custom roles). ABAC-style **record scope**: for owner-scoped resources a user
without `<module>.all` sees and changes only records they own; assignment to others needs `.all`. Role-granting is itself guarded
(only `tenant.admin` may grant powerful roles; the last administrator cannot be removed or deactivated). A deactivated user is blocked on the very next request.

## Generic resource framework (`shared/`)
`EntityDef` + `Field` declare a resource; `CrudService` supplies list / get / create / patch / delete with: field whitelist (no mass assignment),
typed validation with per-field errors, filtering / sorting / search / paging, owner scope, **optimistic locking** (`version` mandatory on update, 409 on conflict),
audit before/after, and an outbox event – all in the caller's transaction. Business rules live in hooks (`LeadHook`, `OpportunityHook`, …) and
workflow services (`LeadService`, `OpportunityService`). New modules (products, tickets, campaigns) are mostly declarations. The same `Field` model
is the extension point for custom fields (SRS 5.17).

## Events (SRS 8)
`OutboxService.publish` writes the event row in the business transaction (`Propagation.MANDATORY`). `OutboxDispatcher` claims rows with
`FOR UPDATE SKIP LOCKED` through a security-definer function (the only cross-tenant door), hands them to an `EventPublisher`, and records success or
failure with exponential back-off; after 8 attempts a row is parked as `FAILED` for replay. Delivery is **at least once**; `ConsumerRunner` makes consumers
idempotent through `integration.processed_events`. Implemented consumers: lead assignment (round-robin, follow-up task, response timer) and customer onboarding (tasks when an opportunity is won).
The envelope matches SRS 8.2. Swapping `InProcessEventPublisher` for a RabbitMQ publisher changes no business code.

## Deliberate deviations from the SRS (and why)
| SRS says | Done here | Reason / how to converge |
|---|---|---|
| Keycloak for identity | Built-in provider in schema `idp` (bcrypt, lockout, rotating refresh tokens with reuse detection); resource server accepts any OIDC issuer via `crm.auth.mode=oidc` | Keycloak is not installed and Docker is unavailable. Passwords are kept out of CRM tables as required. Switch = set the issuer URI; `identity.users.idp_subject` already maps the `sub` claim |
| RabbitMQ | Outbox + in-process publisher | Not installed; publisher interface is the seam |
| OpenSearch | PostgreSQL trigram search | Same – derived, not authoritative, so can be added later without migration of truth |
| MinIO / S3 | `ObjectStore` port with a local-disk adapter | Same |
| API gateway (APISIX) | None; login lockout only | Rate limiting belongs at the gateway |
| Table inventory (6.2, ~150 tables) | ~30 tables for the implemented modules | Added per phase, with migrations |

## Data standards followed (SRS 6.3)
UUID keys, `timestamptz`, `numeric` money with currency codes, tenant id + audit columns + `version` on tenant tables, tenant-aware unique constraints
(e.g. one default pipeline per tenant), JSONB only for `custom` extension payloads, soft archive only for documents.

## Known limitations
* Access token lifetime 15 min, refresh token 14 days, HS256 signing with a shared secret (`CRM_JWT_SECRET`); Keycloak would use asymmetric keys.
* The web client keeps the refresh token in `sessionStorage` (tab-scoped) and the access token in memory.
* No MFA, SSO, e-mail delivery, notifications centre, or scheduled jobs (overdue-task and inactivity events) yet.
* Lead scoring weights are code constants (v1); tenant-configurable scoring is planned with the intelligence phase.
* Dashboard figures are live queries (fine for SMB volumes); materialised views arrive with advanced reporting.
