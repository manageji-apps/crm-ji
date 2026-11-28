import { useState } from 'react';
import { App, Button, Card, Col, Input, Modal, Popconfirm, Row, Space, Statistic, Table, Tabs } from 'antd';
import { useQuery } from '@tanstack/react-query';
import dayjs from 'dayjs';
import { api } from '../api';
import ResourcePage from '../components/ResourcePage';
import { d, dt, money, opts, tag } from '../format';
import { SignDialog, downloadFile } from '../components/Sign';

const accountRef = { resource: 'accounts', label: (r: any) => r.name, initial: (r: any) => r?.accountName };
const userCols = [{ key: 'ownerName', title: 'Owner' }];

/** A row button that calls a workflow endpoint, optionally asking for a reason first. */
function Step({ label, path, reload, ask, danger, body }: { label: string; path: string; reload: () => void; ask?: string; danger?: boolean; body?: Record<string, unknown> }) {
  const { message } = App.useApp();
  const [open, setOpen] = useState(false);
  const [text, setText] = useState('');
  const run = async (extra: Record<string, unknown> = {}) => {
    try { await api(path, { body: { ...body, ...extra } }); message.success(`${label} done`); setOpen(false); setText(''); reload(); } catch (e) { message.error((e as Error).message); }
  };
  return (
    <>
      <Button size="small" danger={danger} onClick={() => (ask ? setOpen(true) : run())}>{label}</Button>
      {ask && <Modal open={open} title={label} onCancel={() => setOpen(false)} onOk={() => run({ [ask]: text })} okText={label} okButtonProps={{ disabled: !text.trim() }}>
        <Input.TextArea aria-label={ask} rows={3} value={text} onChange={(e) => setText(e.target.value)} placeholder={`Enter the ${ask}`} />
      </Modal>}
    </>
  );
}

function ContractSign({ id, reload }: { id: string; reload: () => void }) {
  const { message } = App.useApp();
  const [open, setOpen] = useState(false);
  return (<>
    <Button size="small" onClick={() => setOpen(true)}>Sign</Button>
    <SignDialog open={open} title="Sign contract" path={`/contracts/${id}/sign`} onClose={() => setOpen(false)} onDone={() => { setOpen(false); message.success('Signed'); reload(); }} />
  </>);
}
/** Signature evidence: who signed, when, and whether the contract still matches what was signed. */
function Evidence({ id }: { id: string }) {
  const [open, setOpen] = useState(false);
  const { data } = useQuery({ queryKey: ['sigs', id], enabled: open, queryFn: () => api(`/contracts/${id}/signatures`) });
  return (<>
    <Button size="small" onClick={() => setOpen(true)}>Signatures</Button>
    <Modal open={open} title="Signature evidence" footer={null} onCancel={() => setOpen(false)} width={640}>
      <Table size="small" rowKey="id" pagination={false} dataSource={data?.signatures ?? []} columns={[
        { title: 'Signer', dataIndex: 'signerName' }, { title: 'Type', dataIndex: 'signerKind' }, { title: 'When', dataIndex: 'signedAt', render: dt },
        { title: 'From', dataIndex: 'sourceIp' }, { title: 'Unchanged since', dataIndex: 'matchesCurrentDocument', render: (v: boolean) => (v ? 'Yes' : 'NO - edited after signing') }]} />
    </Modal>
  </>);
}

export function Orders() {
  return (
    <ResourcePage resource="sales-orders" title="Sales orders" perm="order" noDelete
      filters={[{ name: 'status', label: 'Status', type: 'select', options: opts('DRAFT', 'CONFIRMED', 'FULFILLED', 'CANCELLED') }]}
      rowActions={(r, reload) => (
        <Space size={4}>
          {r.status === 'DRAFT' && <Step label="Confirm" path={`/sales-orders/${r.id}/confirm`} reload={reload} />}
          {r.status === 'CONFIRMED' && <Step label="Fulfil" path={`/sales-orders/${r.id}/fulfil`} reload={reload} />}
          <Button size="small" onClick={() => downloadFile(`/sales-orders/${r.id}/pdf`, `${r.number}.pdf`)}>PDF</Button>
          {['DRAFT', 'CONFIRMED'].includes(r.status) && <Step label="Cancel" ask="reason" danger path={`/sales-orders/${r.id}/cancel`} reload={reload} />}
        </Space>)}
      fields={[
        { name: 'accountId', label: 'Account', type: 'ref', required: true, createOnly: true, ref: accountRef },
        { name: 'total', label: 'Total', type: 'number' }, { name: 'currency', label: 'Currency', type: 'text' }, { name: 'ownerId', label: 'Owner', type: 'owner' },
        { name: 'orderDate', label: 'Order date', type: 'date' }, { name: 'deliveryDate', label: 'Delivery date', type: 'date' },
        { name: 'deliveryStatus', label: 'Delivery status', type: 'text' }, { name: 'erpReference', label: 'ERP reference', type: 'text' }, { name: 'notes', label: 'Notes', type: 'textarea' },
      ]}
      columns={[{ key: 'number', title: 'Order', sorter: true }, { key: 'accountName', title: 'Account' }, { key: 'status', title: 'Status', render: tag },
        { key: 'total', title: 'Total', render: (v, r) => money(v, r.currency) }, { key: 'orderDate', title: 'Date', render: d }, ...userCols]} />
  );
}

export function Contracts() {
  return (
    <ResourcePage resource="contracts" title="Contracts" perm="contract" noDelete
      filters={[{ name: 'status', label: 'Status', type: 'select', options: opts('DRAFT', 'IN_REVIEW', 'APPROVED', 'SIGNED', 'ACTIVE', 'EXPIRED', 'TERMINATED', 'RENEWED') }]}
      rowActions={(r, reload) => {
        const s = (label: string, step: string, extra: any = {}) => <Step key={step} label={label} path={`/contracts/${r.id}/${step}`} reload={reload} {...extra} />;
        return (
          <Space size={4}>
            {r.status === 'DRAFT' && s('Submit', 'submit')}
            {r.status === 'IN_REVIEW' && <>{s('Approve', 'approve')}{s('Reject', 'reject', { danger: true })}</>}
            {r.status === 'APPROVED' && <ContractSign id={r.id} reload={reload} />}
            <Button size="small" onClick={() => downloadFile(`/contracts/${r.id}/pdf`, `${r.number}.pdf`)}>PDF</Button>
            {['SIGNED', 'ACTIVE'].includes(r.status) && <Evidence id={r.id} />}
            {r.status === 'SIGNED' && s('Activate', 'activate')}
            {['SIGNED', 'ACTIVE'].includes(r.status) && s('Terminate', 'terminate', { ask: 'reason', danger: true })}
            {['SIGNED', 'ACTIVE', 'EXPIRED'].includes(r.status) && s('Renew', 'renew')}
          </Space>);
      }}
      fields={[
        { name: 'title', label: 'Title', type: 'text', required: true, wide: true }, { name: 'accountId', label: 'Account', type: 'ref', required: true, createOnly: true, ref: accountRef },
        { name: 'startDate', label: 'Start', type: 'date' }, { name: 'endDate', label: 'End', type: 'date' }, { name: 'value', label: 'Value', type: 'number' }, { name: 'currency', label: 'Currency', type: 'text' },
        { name: 'autoRenew', label: 'Auto-renew', type: 'switch' }, { name: 'renewalNoticeDays', label: 'Renewal notice (days)', type: 'number' }, { name: 'ownerId', label: 'Owner', type: 'owner' },
        { name: 'terms', label: 'Terms', type: 'textarea', wide: true },
      ]}
      columns={[{ key: 'number', title: 'Contract', sorter: true }, { key: 'title', title: 'Title' }, { key: 'accountName', title: 'Account' }, { key: 'status', title: 'Status', render: tag },
        { key: 'contractVersion', title: 'Ver.' }, { key: 'endDate', title: 'Ends', render: d, sorter: true }, { key: 'value', title: 'Value', render: (v, r) => money(v, r.currency) }]} />
  );
}

export function Subscriptions() {
  const { data } = useQuery({ queryKey: ['sub-metrics'], queryFn: () => api('/subscriptions/metrics'), staleTime: 0 });
  return (
    <>
      <Row gutter={[16, 16]} style={{ marginBottom: 16 }}>
        {(data?.currencies ?? []).map((c: any) => (
          <Col xs={24} key={c.currency}><Card size="small" title={`Recurring revenue (${c.currency})`}><Row gutter={16}>
            <Col xs={12} md={4}><Statistic title="MRR" value={money(c.mrr, c.currency)} /></Col><Col xs={12} md={4}><Statistic title="ARR" value={money(c.arr, c.currency)} /></Col>
            <Col xs={12} md={4}><Statistic title="Active" value={c.active} /></Col><Col xs={12} md={4}><Statistic title="Churned (30d)" value={c.churned30d} /></Col>
            <Col xs={12} md={4}><Statistic title="Churn rate" value={`${c.churnRate30d}%`} /></Col><Col xs={12} md={4}><Statistic title="Renewals (90d)" value={c.renewals90d} /></Col>
          </Row></Card></Col>))}
      </Row>
      <ResourcePage resource="subscriptions" title="Subscriptions" perm="subscription" noDelete
        filters={[{ name: 'status', label: 'Status', type: 'select', options: opts('TRIAL', 'ACTIVE', 'PAST_DUE', 'CANCELLED', 'EXPIRED') }]}
        rowActions={(r, reload) => ['TRIAL', 'ACTIVE', 'PAST_DUE'].includes(r.status) && <Step label="Cancel" ask="reason" danger path={`/subscriptions/${r.id}/cancel`} reload={reload} />}
        fields={[
          { name: 'accountId', label: 'Account', type: 'ref', required: true, createOnly: true, ref: accountRef }, { name: 'plan', label: 'Plan', type: 'text', required: true },
          { name: 'billingPeriod', label: 'Billing', type: 'select', options: opts('MONTHLY', 'QUARTERLY', 'YEARLY') }, { name: 'amount', label: 'Amount', type: 'number', required: true },
          { name: 'currency', label: 'Currency', type: 'text' }, { name: 'status', label: 'Status', type: 'select', options: opts('TRIAL', 'ACTIVE', 'PAST_DUE', 'EXPIRED') },
          { name: 'startDate', label: 'Start', type: 'date' }, { name: 'renewalDate', label: 'Renewal date', type: 'date' }, { name: 'autoRenew', label: 'Auto-renew', type: 'switch' }, { name: 'ownerId', label: 'Owner', type: 'owner' },
        ]}
        columns={[{ key: 'plan', title: 'Plan', sorter: true }, { key: 'accountName', title: 'Account' }, { key: 'status', title: 'Status', render: tag }, { key: 'billingPeriod', title: 'Billing' },
          { key: 'amount', title: 'Amount', render: (v, r) => money(v, r.currency) }, { key: 'mrr', title: 'MRR', render: (v, r) => money(v, r.currency) }, { key: 'renewalDate', title: 'Renews', render: d, sorter: true }]} />
    </>
  );
}

export function Partners() {
  return (
    <Tabs items={[
      { key: 'p', label: 'Partners', children: (
        <ResourcePage resource="partners" title="Partners & channel" perm="partner" noDelete
          filters={[{ name: 'kind', label: 'Type', type: 'select', options: opts('DEALER', 'DISTRIBUTOR', 'RESELLER', 'REFERRAL') }, { name: 'status', label: 'Status', type: 'select', options: opts('PROSPECT', 'ONBOARDING', 'VERIFIED', 'ACTIVE', 'SUSPENDED', 'TERMINATED') }]}
          rowActions={(r, reload) => (
            <Space size={4}>
              {['PROSPECT', 'ONBOARDING'].includes(r.status) && <Step label="Verify" path={`/partners/${r.id}/status`} body={{ status: 'VERIFIED' }} reload={reload} />}
              {['VERIFIED', 'SUSPENDED'].includes(r.status) && <Step label="Activate" path={`/partners/${r.id}/status`} body={{ status: 'ACTIVE' }} reload={reload} />}
              {r.status === 'ACTIVE' && <Step label="Suspend" danger path={`/partners/${r.id}/status`} body={{ status: 'SUSPENDED' }} reload={reload} />}
            </Space>)}
          fields={[
            { name: 'name', label: 'Name', type: 'text', required: true }, { name: 'kind', label: 'Type', type: 'select', options: opts('DEALER', 'DISTRIBUTOR', 'RESELLER', 'REFERRAL') },
            { name: 'tier', label: 'Tier', type: 'text' }, { name: 'territoryId', label: 'Territory', type: 'ref', ref: { resource: 'territories', label: (r: any) => r.name, initial: (r: any) => r?.territoryName } },
            { name: 'contactName', label: 'Contact', type: 'text' }, { name: 'email', label: 'E-mail', type: 'text' }, { name: 'phone', label: 'Phone', type: 'text' }, { name: 'taxId', label: 'Tax / registration ID', type: 'text' },
            { name: 'commissionPct', label: 'Commission %', type: 'number' }, { name: 'salesTarget', label: 'Sales target', type: 'number' }, { name: 'notes', label: 'Notes', type: 'textarea' },
          ]}
          columns={[{ key: 'name', title: 'Partner', sorter: true }, { key: 'kind', title: 'Type', render: tag }, { key: 'status', title: 'Status', render: tag }, { key: 'territoryName', title: 'Territory' },
            { key: 'commissionPct', title: 'Commission', render: (v) => `${v}%` }, { key: 'registeredDeals', title: 'Registered deals' }]} />) },
      { key: 'd', label: 'Deal registrations', children: (
        <ResourcePage resource="deal-registrations" title="Deal registrations" perm="partner" noDelete
          rowActions={(r, reload) => r.status === 'PENDING' && (
            <Space size={4}><Step label="Approve" path={`/deal-registrations/${r.id}/approve`} reload={reload} /><Step label="Reject" ask="reason" danger path={`/deal-registrations/${r.id}/reject`} reload={reload} /></Space>)}
          fields={[{ name: 'partnerId', label: 'Partner', type: 'ref', required: true, createOnly: true, ref: { resource: 'partners', label: (r: any) => r.name, initial: (r: any) => r?.partnerName } },
            { name: 'opportunityId', label: 'Opportunity', type: 'ref', required: true, createOnly: true, ref: { resource: 'opportunities', label: (r: any) => r.name, initial: (r: any) => r?.opportunityName } },
            { name: 'expectedValue', label: 'Expected value', type: 'number' }]}
          columns={[{ key: 'partnerName', title: 'Partner' }, { key: 'opportunityName', title: 'Opportunity' }, { key: 'status', title: 'Status', render: tag }, { key: 'protectedUntil', title: 'Protected until', render: d }, { key: 'decisionReason', title: 'Reason' }]} />) },
    ]} />
  );
}

export function Territories() {
  const user = { name: 'managerId', label: 'Manager', type: 'owner' as const };
  return (
    <ResourcePage resource="territories" title="Territories" perm="territory" defaultSort="name"
      fields={[{ name: 'name', label: 'Name', type: 'text', required: true }, { name: 'kind', label: 'Type', type: 'select', options: opts('COUNTRY', 'STATE', 'CITY', 'CUSTOM') },
        { name: 'parentId', label: 'Parent', type: 'ref', ref: { resource: 'territories', label: (r: any) => r.name, initial: (r: any) => r?.parentName } }, user,
        { name: 'cities', label: 'Cities (accounts here are allocated automatically)', type: 'tags', wide: true }, { name: 'states', label: 'States', type: 'tags', wide: true },
        { name: 'revenueTarget', label: 'Revenue target', type: 'number' }, { name: 'active', label: 'Active', type: 'switch' }, { name: 'description', label: 'Description', type: 'textarea' }]}
      columns={[{ key: 'name', title: 'Territory', sorter: true }, { key: 'kind', title: 'Type', render: tag }, { key: 'parentName', title: 'Parent' }, { key: 'managerName', title: 'Manager' },
        { key: 'accountCount', title: 'Accounts' }, { key: 'wonRevenue', title: 'Won revenue', render: (v) => money(v) }, { key: 'revenueTarget', title: 'Target', render: (v) => (v ? money(v) : '') }]} />
  );
}

export function Targets() {
  return (
    <ResourcePage resource="sales-targets" title="Sales targets" perm="target"
      fields={[{ name: 'scope', label: 'Scope', type: 'select', required: true, createOnly: true, options: opts('USER', 'TEAM', 'TERRITORY', 'PARTNER') },
        { name: 'userId', label: 'Salesperson', type: 'owner', help: 'For scope USER' },
        { name: 'territoryId', label: 'Territory', type: 'ref', ref: { resource: 'territories', label: (r: any) => r.name, initial: (r: any) => r?.territoryName } },
        { name: 'partnerId', label: 'Partner', type: 'ref', ref: { resource: 'partners', label: (r: any) => r.name, initial: (r: any) => r?.partnerName } },
        { name: 'metric', label: 'Metric', type: 'select', options: opts('REVENUE', 'QUANTITY', 'CONVERSION') }, { name: 'period', label: 'Period', type: 'select', required: true, options: opts('MONTH', 'QUARTER', 'YEAR') },
        { name: 'periodStart', label: 'From', type: 'date', required: true }, { name: 'periodEnd', label: 'To', type: 'date', required: true },
        { name: 'targetValue', label: 'Target', type: 'number', required: true }, { name: 'label', label: 'Label', type: 'text' }]}
      columns={[{ key: 'label', title: 'Target', render: (v, r) => v || r.userName || r.territoryName || r.partnerName || r.scope }, { key: 'scope', title: 'Scope', render: tag }, { key: 'metric', title: 'Metric' },
        { key: 'periodStart', title: 'From', render: d }, { key: 'targetValue', title: 'Target' }, { key: 'achieved', title: 'Achieved' },
        { key: 'achieved', title: 'Attainment', render: (_, r) => (Number(r.targetValue) ? `${Math.round((100 * Number(r.achieved)) / Number(r.targetValue))}%` : '') }]} />
  );
}

export function Visits() {
  const { message } = App.useApp();
  const here = (): Promise<{ lat: number; lng: number }> => new Promise((res, rej) => (navigator.geolocation
    ? navigator.geolocation.getCurrentPosition((p) => res({ lat: +p.coords.latitude.toFixed(6), lng: +p.coords.longitude.toFixed(6) }), () => rej(new Error('Location permission was not given: check-in needs your location')))
    : rej(new Error('This browser cannot provide a location'))));
  return (
    <ResourcePage resource="visits" title="Field visits" perm="visit" noDelete
      filters={[{ name: 'status', label: 'Status', type: 'select', options: opts('PLANNED', 'CHECKED_IN', 'COMPLETED', 'CANCELLED') }]}
      rowActions={(r, reload) => (
        <Space size={4}>
          {r.status === 'PLANNED' && <Button size="small" onClick={async () => { try { await api(`/visits/${r.id}/check-in`, { body: await here() }); reload(); } catch (e) { message.error((e as Error).message); } }}>Check in</Button>}
          {r.status === 'CHECKED_IN' && <Step label="Check out" ask="notes" path={`/visits/${r.id}/check-out`} reload={reload} />}
          {r.status === 'COMPLETED' && !r.verified && <Step label="Verify" path={`/visits/${r.id}/verify`} reload={reload} />}
        </Space>)}
      fields={[{ name: 'accountId', label: 'Account', type: 'ref', required: true, createOnly: true, ref: accountRef }, { name: 'plannedFor', label: 'Planned for', type: 'date' }, { name: 'purpose', label: 'Purpose', type: 'text' },
        { name: 'routeOrder', label: 'Route order', type: 'number' }, { name: 'travelExpense', label: 'Travel expense', type: 'number' }, { name: 'currency', label: 'Currency', type: 'text' },
        { name: 'notes', label: 'Notes', type: 'textarea' }, { name: 'outcome', label: 'Outcome', type: 'textarea' }, { name: 'ownerId', label: 'Owner', type: 'owner' }]}
      columns={[{ key: 'plannedFor', title: 'Date', render: d, sorter: true }, { key: 'accountName', title: 'Account' }, { key: 'status', title: 'Status', render: tag }, { key: 'purpose', title: 'Purpose' },
        { key: 'checkInAt', title: 'Checked in', render: dt }, { key: 'verified', title: 'Verified', render: (v) => (v ? tag('APPROVED') : '') }, ...userCols]} />
  );
}

function Subscribe() {
  const { message } = App.useApp();
  const [url, setUrl] = useState<string | null>(null);
  return (<>
    <Button onClick={async () => { try { const r = await api<{ path: string }>('/calendar/feed', { body: {} }); setUrl(`${location.origin}${r.path}`); } catch (e) { message.error((e as Error).message); } }}>Subscribe in Google / Outlook</Button>
    <Modal open={!!url} title="Calendar subscription link" footer={null} onCancel={() => setUrl(null)}>
      <p>Add this address as an <b>internet calendar</b> (Google Calendar: Other calendars, From URL; Outlook: Add calendar, Subscribe from web). It is read-only and shows your events from 2 weeks ago to about 12 weeks ahead.</p>
      <Input.TextArea aria-label="feed url" readOnly rows={3} value={url ?? ''} onFocus={(e) => e.target.select()} />
      <p style={{ marginTop: 8, color: '#a8071a' }}>Treat it like a password: anyone with the link can read your calendar. Creating a new link disables this one. It is shown only now.</p>
    </Modal>
  </>);
}

export function CalendarPage() {
  const [week, setWeek] = useState(0);
  const from = dayjs().startOf('week').add(week * 7, 'day'), to = from.add(14, 'day');
  const { data } = useQuery({ queryKey: ['calendar', week], staleTime: 0, queryFn: () => api<any[]>(`/calendar?from=${encodeURIComponent(from.toISOString())}&to=${encodeURIComponent(to.toISOString())}`) });
  return (
    <>
      <Card title={`Calendar: ${from.format('DD MMM')} – ${to.subtract(1, 'day').format('DD MMM YYYY')}`} extra={<Space><Subscribe /><Button onClick={() => setWeek(week - 1)}>Previous</Button><Button onClick={() => setWeek(0)}>Today</Button><Button onClick={() => setWeek(week + 1)}>Next</Button></Space>}>
        <Table size="small" rowKey={(r) => `${r.id}-${r.occurrence ?? 0}`} dataSource={data ?? []} pagination={false}
          columns={[{ title: 'When', dataIndex: 'startsAt', render: dt }, { title: 'Title', dataIndex: 'title' }, { title: 'Type', dataIndex: 'kind', render: tag }, { title: 'Where', render: (_, r: any) => r.location || r.meetingUrl },
            { title: 'Owner', dataIndex: 'ownerName' }, { title: 'Repeats', dataIndex: 'recurrence' }]} />
      </Card>
      <div style={{ marginTop: 16 }}>
        <ResourcePage resource="calendar-events" title="My events" perm="calendar"
          fields={[{ name: 'title', label: 'Title', type: 'text', required: true, wide: true }, { name: 'kind', label: 'Type', type: 'select', options: opts('MEETING', 'CALL', 'DEMO', 'APPOINTMENT', 'VISIT', 'OTHER') },
            { name: 'startsAt', label: 'Starts', type: 'datetime', required: true }, { name: 'endsAt', label: 'Ends', type: 'datetime', required: true }, { name: 'location', label: 'Location', type: 'text' },
            { name: 'meetingUrl', label: 'Meeting link', type: 'text' }, { name: 'recurrence', label: 'Repeats', type: 'select', options: opts('DAILY', 'WEEKLY', 'MONTHLY') }, { name: 'recurrenceUntil', label: 'Repeat until', type: 'date' },
            { name: 'shared', label: 'Share with team', type: 'switch' }, { name: 'status', label: 'Status', type: 'select', options: opts('SCHEDULED', 'COMPLETED', 'CANCELLED') },
            { name: 'minutes', label: 'Minutes', type: 'textarea', wide: true }, { name: 'recordingUrl', label: 'Recording link', type: 'text' }]}
          columns={[{ key: 'startsAt', title: 'Starts', render: dt, sorter: true }, { key: 'title', title: 'Title' }, { key: 'kind', title: 'Type', render: tag }, { key: 'status', title: 'Status', render: tag }, { key: 'shared', title: 'Shared', render: (v) => (v ? 'Yes' : '') }]} />
      </div>
    </>
  );
}

export function Templates() {
  const { message } = App.useApp();
  const [preview, setPreview] = useState<{ html: string; unresolved: string[] } | null>(null);
  const [rec, setRec] = useState('');
  return (
    <>
      <ResourcePage resource="document-templates" title="Document templates" perm="template"
        rowActions={(r) => <Popconfirm title="Preview with a record id" description={<Input aria-label="record id" placeholder="Record id (optional)" value={rec} onChange={(e) => setRec(e.target.value)} />}
          onConfirm={async () => { try { setPreview(await api(`/document-templates/${r.id}/render`, { body: rec.trim() ? { recordId: rec.trim() } : {} })); } catch (e) { message.error((e as Error).message); } }}><Button size="small">Preview</Button></Popconfirm>}
        fields={[{ name: 'name', label: 'Name', type: 'text', required: true }, { name: 'kind', label: 'Kind', type: 'select', options: opts('QUOTATION', 'PROPOSAL', 'CONTRACT', 'AGREEMENT', 'LETTER', 'MINUTES', 'REPORT', 'EMAIL', 'OTHER') },
          { name: 'entityType', label: 'Fills from', type: 'select', options: opts('lead', 'account', 'contact', 'opportunity', 'quotation', 'ticket', 'contract', 'order') }, { name: 'active', label: 'Active', type: 'switch' },
          { name: 'body', label: 'Body (HTML with {{customer.name}}, {{opportunity.amount}}, {{#if x}}…{{/if}})', type: 'textarea', required: true, wide: true }]}
        columns={[{ key: 'name', title: 'Template', sorter: true }, { key: 'kind', title: 'Kind', render: tag }, { key: 'entityType', title: 'Record type' }, { key: 'templateVersion', title: 'Ver.' }]} />
      <Modal open={!!preview} onCancel={() => setPreview(null)} footer={null} title="Preview" width={720}>
        {preview?.unresolved?.length ? <p style={{ color: '#d46b08' }}>Unresolved: {preview.unresolved.join(', ')}</p> : null}
        <pre style={{ whiteSpace: 'pre-wrap' }}>{preview?.html}</pre>
      </Modal>
    </>
  );
}

export function Automation() {
  const ev = 'e.g. lead.created, opportunity.won, ticket.escalated, contract.expiring';
  return (
    <ResourcePage resource="automation-rules" title="Automation rules" perm="automation"
      fields={[{ name: 'name', label: 'Name', type: 'text', required: true }, { name: 'active', label: 'Active', type: 'switch' }, { name: 'triggerEvent', label: 'Trigger event', type: 'text', required: true, help: ev },
        { name: 'action', label: 'Action', type: 'select', required: true, options: opts('CREATE_TASK', 'NOTIFY', 'ADD_TAG', 'ASSIGN_OWNER') },
        { name: 'conditions', label: 'Conditions (JSON list: [{"field":"rating","op":"EQ","value":"HOT"}])', type: 'json', wide: true },
        { name: 'actionConfig', label: 'Action settings (JSON: {"subject":"Call {{name}}","dueInHours":4})', type: 'json', wide: true }, { name: 'description', label: 'Description', type: 'textarea' }]}
      columns={[{ key: 'name', title: 'Rule', sorter: true }, { key: 'triggerEvent', title: 'When' }, { key: 'action', title: 'Then', render: tag }, { key: 'active', title: 'Active', render: (v) => (v ? tag('ACTIVE') : tag('INACTIVE')) },
        { key: 'ruleVersion', title: 'Ver.' }, { key: 'runs', title: 'Runs' }]} />
  );
}

export function CustomFields() {
  return (
    <ResourcePage resource="custom-fields" title="Custom fields" perm="customfield" writePerm="customfield.write" deletePerm="customfield.write"
      fields={[{ name: 'entity', label: 'Applies to', type: 'select', required: true, createOnly: true, options: opts('leads', 'accounts', 'contacts', 'opportunities') },
        { name: 'key', label: 'Key (a-z, 0-9, _)', type: 'text', required: true, createOnly: true }, { name: 'label', label: 'Label', type: 'text', required: true },
        { name: 'type', label: 'Type', type: 'select', required: true, createOnly: true, options: opts('TEXT', 'NUMBER', 'DATE', 'BOOLEAN', 'SELECT') },
        { name: 'options', label: 'Options (for SELECT)', type: 'tags' }, { name: 'required', label: 'Required', type: 'switch' }, { name: 'active', label: 'Active', type: 'switch' }]}
      columns={[{ key: 'entity', title: 'Entity' }, { key: 'key', title: 'Key' }, { key: 'label', title: 'Label' }, { key: 'type', title: 'Type', render: tag }, { key: 'required', title: 'Required', render: (v) => (v ? 'Yes' : '') }]} />
  );
}
