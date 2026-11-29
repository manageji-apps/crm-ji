![CRM Ji logo](CRM-Ji-logo.png)

# CRM Ji

**Customer Relationship Management**

Captures leads, runs your sales pipeline, quotations and contracts, supports customers and measures it all, in one system for the whole organisation.

CRM Ji is a **web application** (works in any modern browser) with a companion **Android / Flutter mobile app**. Each organisation's data is kept apart from every other organisation's, and everyone sees only what their role allows.

---

## Who is it for?

Everyone in your organisation gets a role (or several), and sees only what that role needs. Administrators can adjust roles and permissions.

| Role | What they can do |
|---|---|
| **Administrator** | Everything: all records, users and roles, settings, integrations and the audit trail. |
| **Sales manager** | Pipeline oversight, lead assignment and team visibility. |
| **Sales executive** | Works their own leads, accounts, contacts, opportunities and tasks. |
| **Marketing user** | Lead capture and qualification, campaigns and forms. |
| **Support agent** | Customer-facing tickets and own tasks. |
| **Support manager** | Customer visibility, the whole ticket queue and team oversight. |
| **Analyst / management** | Read-only visibility across the organisation plus reports and dashboards. |
| **Customer (portal)** | A separate customer login that shows only that customer's own company. |

---

## What you can manage

CRM Ji has these main areas:

- **Leads, accounts and contacts**
- **Opportunities and the sales pipeline**
- **Quotations, approvals, sales orders, contracts and subscriptions**
- **Support tickets and SLAs**
- **Marketing campaigns, segments and web forms**
- **Calendar, field visits, tasks, chat and notifications**
- **Partners, territories and sales targets**
- **Reports, dashboards and the AI assistant**
- **Customer portal, integrations and security**

### Leads, accounts and contacts

- Leads are **scored** automatically, duplicates are flagged, and leads can be qualified, disqualified or reopened.
- Leads are **assigned round-robin** and **converted** into an account, contact and opportunity without creating duplicates.
- **Colour-coded rows:** light red when a response or task is overdue.

### Opportunities and the pipeline

- Configurable pipelines with stage rules and a **Kanban board** (drag a deal to move it).
- Stage history, won / lost reasons and a probability-weighted **forecast**.

### Quotations, orders, contracts and subscriptions

- Products, price books and **quotations** with multi-step, configurable **approval** (approver inbox, recall, revise).
- **Sales orders**, **contracts** (draft, review, signed, active, expiring) and recurring **subscriptions** with monthly and annual recurring revenue.
- **PDF output** for quotations, orders, contracts and document templates.
- **E-signature:** staff and customers sign online; each signature records the signer, a hash of the signed text, the time and the IP address. A contract changed after signing is flagged. This is a simple electronic signature, not a certificate-based one.

### Support tickets

- Categories, queues, internal notes, attachments, auto-assignment and customer feedback.
- **SLA clocks** that follow your support hours and pauses, with warnings and escalation.
- **Colour-coded SLA tags:** on time, at risk, breached.

### Marketing

- Campaigns, costs and segments, **e-mail templates**, and **consent-aware sending** (unsubscribed contacts are never mailed).
- **Public web forms** that capture leads with their campaign attribution, plus a performance report.

### Calendar, visits, tasks and chat

- Calendar with a private **calendar link** you can subscribe to from Google Calendar, Outlook or Apple Calendar (one-way).
- **Field visits** and **tasks**, internal **chat** with mentions, and **notifications**.

### Partners, territories and targets

- Partner records and **deal registration**, sales **territories**, and **sales targets** against actuals.

### Customer portal

Customers sign in with their own login (by invitation) and see only their own company. They can **raise and rate tickets, accept or decline quotations, sign contracts, view orders and download PDFs**. Staff invite and deactivate portal users from Integrations; deactivation takes effect straight away.

### Smart behaviour

- **Automation rules** (when something happens, do something) and **custom fields** on records.
- One-tap actions on records (such as Qualify, Approve, Send, Sign, Resolve), shown only to the roles allowed to use them. This is checked on the server, not just hidden on screen.
- **Global search** across leads, accounts, contacts, opportunities, tickets, contracts, orders and partners.

---

## Alerts that tell you what needs attention

Rows and tags are colour-coded, and the dashboards list everything that needs attention.

- 🔴 **Red**: Overdue / breached. A task, response or SLA is past due.
- 🟠 **Orange / gold**: At risk. Due soon or close to breaching.
- 🟢 **Green**: On track. Achieved or healthy.

---

## Dashboard, search and reports

- **Sales dashboard:** KPI tiles with icons, won revenue by month, pipeline by stage, win-rate gauge, lead sources and the largest open opportunities.
- **Executive dashboard:** pipeline value, weighted pipeline, win rate, average deal size and cycle, funnel, forecast by month, lead ageing, won by salesperson, recurring revenue and contracts.
- **Support and marketing dashboards** on the Support tickets and Marketing pages.
- **Report builder:** choose a module, grouping and measure, then view it as a **table, bar, line or pie chart**; save and share reports.
- **Search:** one search box across everything you are allowed to see.

---

## Who can see and change what

Access is controlled by permissions grouped into roles (read and write per module, plus actions such as approve, assign, sign and manage integrations). Users see their own records or the whole team's depending on their role.

| Area | Administrator | Sales manager | Sales executive | Marketing | Support agent | Support manager | Analyst |
|---|---|---|---|---|---|---|---|
| Leads, accounts, contacts | Edit | Edit | Edit own | Leads | View | View | View |
| Opportunities and quotations | Edit | Edit | Edit own | View | View | View | View |
| Support tickets | Edit | View | View | View | Edit | Edit | View |
| Campaigns and forms | Edit | View | View | Edit | View | View | View |
| Reports and dashboards | Edit | Edit | View | View | View | View | View |
| Users, roles, integrations, audit | Edit | View | None | None | None | None | View |

*The table is a summary; the exact permission list is on the Users & roles screen.*

Data is isolated per organisation in the database itself, so one organisation can never read another's records even through a bug in the application.

---

## Works on the web and on your phone

- **Web:** the full system, in any modern browser.
- **Mobile app (Flutter):** **tasks** can be edited offline and are safely retried when the connection returns; **leads** are cached for read-only use; **tickets** work online; and there is a **more** area for orders, contracts and similar records (online only). The on-device cache is encrypted and signing out erases it.
- **Conflicts:** if the same task was changed on two devices, the app shows both versions and lets you choose. Nothing is overwritten silently.

---

## Signing in

1. **Create an organisation:** on the login page choose *Create organization*, enter its name and your details. You become the administrator.
2. **Invite people:** the administrator invites users from *Users & roles* and gives each one or more roles. Each person receives an **invitation code** and sets their own password on the *Accept invitation* tab.
3. **Two-step sign-in (optional but recommended):** under *Security*, scan a QR code with an authenticator app (Google Authenticator, Microsoft Authenticator, Authy). After your password you are asked for a 6-digit code. One-time **recovery codes** are provided in case you lose your phone. The same step is on the mobile app.
4. **Customers** receive an invitation to the portal in the same way and see only their own company.

The administrator can deactivate a person, who is then signed out straight away.

---

## Integrations

- **API keys:** give another system limited access with an `X-API-Key` header. A key holds only the permissions you give it, cannot manage keys or webhooks, only a hash of it is stored, and the full key is shown once.
- **Webhooks:** each event (for example a new lead or a changed ticket) is sent to your URL as signed JSON, retried with back-off, logged with a delivery history and re-sendable. A webhook switches itself off after 25 failures in a row, and addresses on private or internal networks are refused.
- **Messages (SMS, WhatsApp, e-mail):** send to contacts, keep the full conversation history, and honour opt-outs (a STOP reply blocks further sends). Delivery needs a gateway to be configured; without one, messages are recorded but not delivered, and the screen says so.
- **AI assistant:** off by default. Summarises records, suggests next steps and drafts e-mails using only what the user may see, answers questions from approved knowledge articles with citations, and explains lead scores. It uses a built-in rules engine unless a language model is configured.

---

## Backup, history and your data

- **Audit trail:** records who changed what, and when. Signatures cannot be edited or deleted.
- **Documents:** type and content checks, versions, and download limited by permission.
- **Restore check:** a script restores the database into a scratch copy and verifies every table.
- **Your data is yours:** it lives in your own PostgreSQL database, and reports and lists can be exported.

---

## Where things stand today

The **backend** (Spring Boot, PostgreSQL), the **web app** (React) and the **mobile app** (Flutter) are built and run locally. They pass our automated checks: 114 backend tests, 28 mobile tests and browser journeys for the main screens, including the customer portal and two-step sign-in (last checked 29 Nov 2026).

**What this means for you**

- It runs on a computer you control today. It is not yet deployed to a hosted service or published in the Play Store or App Store.
- The mobile app has been tested with automated tests and in a browser, not on a real phone, and the Windows desktop build is not done.

**Not included yet**

- Browser single sign-on (SSO) with an identity provider
- ERP adapters
- A visual BPMN workflow designer
- OpenSearch-based search (search uses the database)
- A rich document editor
- Mailbox sync and two-way calendar sync
- A real language model run (the AI assistant uses rules unless one is configured)
- SMS and WhatsApp provider integration (Twilio, Meta)
- Non-Latin text in PDFs (prints as `?`)
- Encryption of stored webhook secrets
- Push notifications

---

## Frequently asked questions

**Do we need internet to use CRM Ji?**  
The web app needs a connection to the server. The mobile app lets you edit tasks offline and syncs when you reconnect.

**Where is our data stored?**  
In the PostgreSQL database of the server you run. Each organisation's rows are separated by the database itself.

**Can several people use it at once?**  
Yes. Each person has their own login and role, and edits are protected against overwriting each other.

**What if someone leaves the organisation?**  
The administrator deactivates the account, which takes effect straight away.

**Can customers log in?**  
Yes. Invited customers use the portal and see only their own company's tickets, quotations, contracts and orders.

**Can I connect other systems?**  
Yes, with API keys and signed webhooks. ERP adapters are not built yet.

**Is the e-signature legally binding?**  
It is a simple electronic signature with an evidence trail. If you need a certificate-based (qualified) signature, check with your legal adviser; that is not built.

**Is there an iPhone version?**  
Not tested. The mobile app is built with Flutter, so an iOS build is possible, but only the Android / web builds have been exercised.
