import { useState } from 'react';
import { faBullhorn, faChartPie, faCircleCheck, faFilter, faSackDollar, faTrophy, faUserPlus, faWallet } from '@fortawesome/free-solid-svg-icons';
import { Funnel, HBars, Kpi, Panel } from '../components/Viz';
import { Alert, App, Button, Card, Col, Descriptions, Drawer, Form, Input, InputNumber, Modal, Popconfirm, Row, Select, Space, Statistic, Table, Tabs, Tag, Typography } from 'antd';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, ApiError, Page, qs, useAuth } from '../api';
import ResourcePage, { RefSelect } from '../components/ResourcePage';
import { d, dt, money, opts, tag } from '../format';

const errText = (e: unknown) => {
  const err = e as ApiError;
  return err.details?.length ? err.details.map((x) => `${x.field}: ${x.message}`).join('; ') : err.message;
};
const pct = (v: any) => (v == null ? '—' : `${Number(v)}%`);
const consentTag = (v: any) => (v ? <Tag color="green">Consent</Tag> : <Tag color="red">No consent</Tag>);

/* ---------------------------------------------------------------- campaign detail */
function CampaignDrawer({ id, onClose }: { id: string; onClose: () => void }) {
  const { message } = App.useApp();
  const qc = useQueryClient();
  const can = useAuth((s) => s.can);
  const camp = useQuery({ queryKey: ['campaign', id], queryFn: () => api<any>(`/campaigns/${id}`) });
  const perf = useQuery({ staleTime: 0, queryKey: ['campaign-perf', id], queryFn: () => api<any>(`/campaigns/${id}/performance`) });
  const mailStatus = useQuery({ queryKey: ['mail-status'], queryFn: () => api<any>('/marketing/mail-status') });
  const delivers = !!mailStatus.data?.delivers;
  const [memberPage, setMemberPage] = useState(0);
  const members = useQuery({ staleTime: 0, queryKey: ['campaign-members', id, memberPage], queryFn: () => api<Page>(`/campaigns/${id}/members${qs({ page: memberPage, size: 20 })}`) });
  const costs = useQuery({ queryKey: ['campaign-costs', id], queryFn: () => api<Page>(`/campaign-costs${qs({ campaignId: id, size: 100 })}`) });
  const events = useQuery({ staleTime: 0, queryKey: ['campaign-events', id], queryFn: () => api<Page>(`/campaigns/${id}/events?size=50`) });
  const [lead, setLead] = useState<string>(), [contact, setContact] = useState<string>();
  const [costForm] = Form.useForm();
  const c = camp.data, p = perf.data;
  const closed = c && ['COMPLETED', 'CANCELLED'].includes(c.status);

  const refresh = () => { for (const k of ['campaign', 'campaign-perf', 'campaign-members', 'campaign-costs', 'campaign-events', 'campaigns', 'marketing-dash']) void qc.invalidateQueries({ queryKey: [k] }); };
  const run = async (fn: () => Promise<any>, ok: string | ((r: any) => string)) => {
    try { const r = await fn(); message.success(typeof ok === 'function' ? ok(r) : ok); refresh(); }
    catch (e) { message.error(errText(e)); }
  };
  const setStatus = (status: string, text: string) => run(() => api(`/campaigns/${id}`, { method: 'PATCH', body: { status, version: c.version } }), text);

  return (
    <Drawer open width={860} onClose={onClose} title={c ? <Space>{c.name} {tag(c.status)}</Space> : 'Campaign'} destroyOnHidden
      extra={c && (
        <Space>
          {can('campaign.write') && c.status === 'DRAFT' && <Button type="primary" onClick={() => setStatus('ACTIVE', 'Campaign started')}>Start campaign</Button>}
          {can('campaign.send') && c.status === 'ACTIVE' && c.channel === 'EMAIL' && (
            <Popconfirm title="Send to everyone who has not been sent yet?" description="Recipients without consent, without an e-mail address or who opted out are skipped and logged."
              okText="Send" onConfirm={() => run(() => api<any>(`/campaigns/${id}/send`, { method: 'POST' }),
                (r) => `${r.sent} ${r.delivered ? 'sent' : 'recorded as sent'}, ${r.skipped} skipped${r.failed ? `, ${r.failed} failed (will be retried by the next send)` : ''}${r.delivered ? '' : ' (nothing was delivered: no e-mail provider)'}`)}>
              <Button type="primary">Send now</Button>
            </Popconfirm>
          )}
          {can('campaign.write') && c.status === 'ACTIVE' && <Button onClick={() => setStatus('COMPLETED', 'Campaign completed')}>Complete</Button>}
          {can('campaign.write') && ['DRAFT', 'ACTIVE'].includes(c.status) && (
            <Popconfirm title="Cancel this campaign?" onConfirm={() => setStatus('CANCELLED', 'Campaign cancelled')}><Button danger>Cancel campaign</Button></Popconfirm>
          )}
        </Space>
      )}>
      {c && p && (
        <Tabs items={[
          { key: 'o', label: 'Performance', children: (
            <Space direction="vertical" style={{ width: '100%' }} size="middle">
              {c.channel === 'EMAIL' && !delivers && <Alert type="info" showIcon message="No e-mail provider is connected yet. “Send now” records who would be e-mailed and who was skipped for consent; nothing is delivered." />}
              <Descriptions size="small" column={3} bordered>
                <Descriptions.Item label="Channel">{c.channel}</Descriptions.Item>
                <Descriptions.Item label="Dates">{d(c.startDate) || '—'} → {d(c.endDate) || '—'}</Descriptions.Item>
                <Descriptions.Item label="Owner">{c.ownerName ?? '—'}</Descriptions.Item>
                <Descriptions.Item label="Template">{c.templateName ?? '—'}</Descriptions.Item>
                <Descriptions.Item label="Segment">{c.segmentName ?? '—'}</Descriptions.Item>
                <Descriptions.Item label="Budget">{c.budget == null ? '—' : money(c.budget, c.currency)}</Descriptions.Item>
              </Descriptions>
              <Row gutter={[12, 12]}>
                {[['Members', p.members], ['Sent', p.sent], ['Responded', p.responded], ['Response rate', pct(p.responseRate)], ['Skipped', p.excluded],
                  ['Leads', p.leads], ['Qualified', p.qualified], ['Converted', p.converted], ['Deals won', p.wonCount],
                  ['Won value', money(p.wonAmount, c.currency)], ['Spent', money(p.spent, c.currency)], ['Cost per lead', p.costPerLead == null ? '—' : money(p.costPerLead, c.currency)],
                  ['ROI', pct(p.roiPct)]].map(([t, v]) => (
                  <Col key={t as string} xs={12} md={6}><Card size="small"><Statistic title={t as string} value={v as any} valueStyle={{ fontSize: 20 }} /></Card></Col>))}
              </Row>
              <Typography.Text type="secondary">Leads are attributed through web forms and the campaign set on a lead. Won value is the deals converted from those leads.</Typography.Text>
            </Space>) },
          { key: 'm', label: `Members (${members.data?.total ?? 0})`, children: (
            <>
              {can('campaign.write') && !closed && (
                <Space wrap style={{ marginBottom: 12 }}>
                  <div style={{ width: 220 }}><RefSelect value={lead} onChange={setLead} resource="leads" label={(r) => r.name} placeholder="Add a lead" /></div>
                  <Button disabled={!lead} onClick={() => run(() => api(`/campaigns/${id}/members`, { body: { leadIds: [lead] } }), 'Added').then(() => setLead(undefined))}>Add lead</Button>
                  <div style={{ width: 220 }}><RefSelect value={contact} onChange={setContact} resource="contacts" label={(r) => `${r.firstName ?? ''} ${r.lastName}`.trim()} placeholder="Add a contact" /></div>
                  <Button disabled={!contact} onClick={() => run(() => api(`/campaigns/${id}/members`, { body: { contactIds: [contact] } }), 'Added').then(() => setContact(undefined))}>Add contact</Button>
                  <Button disabled={!c.segmentId} onClick={() => run(() => api<any>(`/campaigns/${id}/members/from-segment`, { method: 'POST' }), (r) => `${r.added} added, ${r.skipped} already members`)}>Add everyone in the segment</Button>
                </Space>
              )}
              <Table size="small" rowKey="id" dataSource={members.data?.items} loading={members.isFetching}
                pagination={{ current: memberPage + 1, pageSize: 20, total: members.data?.total, onChange: (pg) => setMemberPage(pg - 1) }}
                columns={[{ title: 'Name', dataIndex: 'name' }, { title: 'E-mail', dataIndex: 'email' },
                  { title: 'Consent', dataIndex: 'consent', render: consentTag },
                  { title: 'Status', dataIndex: 'status', render: (v, r: any) => <>{tag(v)}{r.excludedReason && <Tag>{r.excludedReason.replace(/_/g, ' ').toLowerCase()}</Tag>}</> },
                  { title: 'Added by', dataIndex: 'origin', render: (v) => v.toLowerCase() },
                  { title: 'Sent', dataIndex: 'sentAt', render: dt },
                  { title: '', render: (_: any, r: any) => can('campaign.write') && !closed && (
                    <Space>
                      {r.status !== 'EXCLUDED' && !r.respondedAt && <Button size="small" onClick={() => run(() => api(`/campaigns/${id}/members/${r.id}/respond`, { method: 'POST' }), 'Marked as responded')}>Responded</Button>}
                      {!['SENT', 'RESPONDED'].includes(r.status) && <Button size="small" danger type="link" onClick={() => run(() => api(`/campaigns/${id}/members/${r.id}`, { method: 'DELETE' }), 'Removed')}>Remove</Button>}
                    </Space>) }]} />
            </>) },
          { key: 'k', label: 'Costs', children: (
            <>
              {can('campaign.write') && !closed && (
                <Form name="campaign_cost" form={costForm} layout="inline" style={{ marginBottom: 12 }}
                  onFinish={(v) => run(() => api('/campaign-costs', { body: { campaignId: id, amount: v.amount, description: v.description || undefined } }), 'Cost added').then(() => costForm.resetFields())}>
                  <Form.Item name="amount" rules={[{ required: true, message: 'Amount?' }]}><InputNumber min={0.01} placeholder="Amount" /></Form.Item>
                  <Form.Item name="description"><Input placeholder="What was it for?" maxLength={500} style={{ width: 240 }} /></Form.Item>
                  <Button htmlType="submit">Add cost</Button>
                </Form>
              )}
              <Table size="small" rowKey="id" pagination={false} dataSource={costs.data?.items}
                columns={[{ title: 'Date', dataIndex: 'incurredOn', render: d }, { title: 'Description', dataIndex: 'description' },
                  { title: 'Amount', dataIndex: 'amount', align: 'right', render: (v) => money(v, c.currency) },
                  { title: '', render: (_: any, r: any) => can('campaign.delete') && <Button size="small" danger type="link" onClick={() => run(() => api(`/campaign-costs/${r.id}`, { method: 'DELETE' }), 'Removed')}>Remove</Button> }]} />
            </>) },
          { key: 'e', label: 'Activity', children: (
            <Table size="small" rowKey="id" pagination={false} dataSource={events.data?.items}
              columns={[{ title: 'When', dataIndex: 'occurredAt', render: dt }, { title: 'Who', dataIndex: 'name' }, { title: 'What', dataIndex: 'kind', render: tag },
                { title: 'Detail', dataIndex: 'detail', render: (v, r: any) => (r.provider === 'LOG_ONLY' ? 'Recorded, not delivered' : r.kind === 'FAILED' ? `Not accepted by the mail server: ${v}` : v) }]} />) },
        ]} />
      )}
    </Drawer>
  );
}

/* ---------------------------------------------------------------- segments */
const SEGMENT_FIELDS = ['status', 'rating', 'minScore', 'tag', 'city', 'sourceId'] as const;
function Segments() {
  const { message } = App.useApp();
  const qc = useQueryClient();
  const can = useAuth((s) => s.can);
  const [edit, setEdit] = useState<any | null | undefined>(undefined);
  const [preview, setPreview] = useState<any>(null);
  const [entity, setEntity] = useState<string>('LEAD');
  const [form] = Form.useForm();
  const { data } = useQuery({ queryKey: ['segments'], queryFn: () => api<Page>('/segments?size=100') });
  const src = useQuery({ queryKey: ['lead-sources'], queryFn: () => api<Page>('/lead-sources?size=100') });
  const open = (row: any | null) => {
    setEdit(row); setEntity(row?.entity ?? 'LEAD');
    form.resetFields();
    if (row) form.setFieldsValue({ name: row.name, description: row.description, entity: row.entity, ...row.criteria });
  };
  const submit = async (v: any) => {
    const criteria: Record<string, unknown> = {};
    for (const k of SEGMENT_FIELDS) if (v[k] !== undefined && v[k] !== null && v[k] !== '') criteria[k] = v[k];
    try {
      if (edit) await api(`/segments/${edit.id}`, { method: 'PATCH', body: { name: v.name, description: v.description ?? null, criteria, version: edit.version } });
      else await api('/segments', { body: { name: v.name, description: v.description, entity: v.entity, criteria } });
      message.success('Saved'); setEdit(undefined); void qc.invalidateQueries({ queryKey: ['segments'] });
    } catch (e) { message.error(errText(e)); }
  };
  const summary = (r: any) => Object.entries(r.criteria ?? {}).map(([k, v]) => `${k}: ${k === 'sourceId' ? (src.data?.items.find((s) => s.id === v)?.name ?? v) : v}`).join(' · ') || 'Everyone';
  return (
    <>
      <div className="page-head"><h2>Segments</h2>{can('campaign.write') && <Button type="primary" onClick={() => open(null)}>New</Button>}</div>
      <Table rowKey="id" size="middle" pagination={false} dataSource={data?.items}
        columns={[{ title: 'Name', dataIndex: 'name' }, { title: 'People', dataIndex: 'entity', render: (v) => (v === 'LEAD' ? 'Leads' : 'Contacts') },
          { title: 'Criteria', render: (_: any, r: any) => summary(r) },
          { title: '', render: (_: any, r: any) => (
            <Space>
              <Button size="small" onClick={async () => { try { setPreview({ row: r, ...(await api<any>(`/segments/${r.id}/preview`)) }); } catch (e) { message.error(errText(e)); } }}>Preview</Button>
              {can('campaign.write') && <Button size="small" onClick={() => open(r)}>Edit</Button>}
              {can('campaign.delete') && <Popconfirm title="Delete this segment?" onConfirm={async () => { try { await api(`/segments/${r.id}`, { method: 'DELETE' }); void qc.invalidateQueries({ queryKey: ['segments'] }); } catch (e) { message.error(errText(e)); } }}><Button size="small" danger>Delete</Button></Popconfirm>}
            </Space>) }]} />
      <Modal open={edit !== undefined} forceRender destroyOnHidden title={edit ? 'Edit segment' : 'New segment'} onCancel={() => setEdit(undefined)} onOk={() => form.submit()} okText="Save">
        <Form name="segment_form" form={form} layout="vertical" onFinish={submit} initialValues={{ entity: 'LEAD' }}>
          <Form.Item name="name" label="Name" rules={[{ required: true, message: 'Please enter a name' }]}><Input maxLength={150} /></Form.Item>
          <Form.Item name="entity" label="People"><Select disabled={!!edit} onChange={setEntity} options={[{ value: 'LEAD', label: 'Leads' }, { value: 'CONTACT', label: 'Contacts' }]} /></Form.Item>
          {entity === 'LEAD' && (
            <>
              <Form.Item name="status" label="Lead status"><Select allowClear options={opts('NEW', 'CONTACTED', 'QUALIFIED')} placeholder="Any open status" /></Form.Item>
              <Form.Item name="rating" label="Rating"><Select allowClear options={opts('HOT', 'WARM', 'COLD')} /></Form.Item>
              <Form.Item name="minScore" label="Minimum score"><InputNumber min={0} max={100} /></Form.Item>
              <Form.Item name="sourceId" label="Lead source"><Select allowClear options={(src.data?.items ?? []).map((s) => ({ value: s.id, label: s.name }))} /></Form.Item>
            </>
          )}
          {entity === 'CONTACT' && <Form.Item name="city" label="City"><Input maxLength={100} /></Form.Item>}
          <Form.Item name="tag" label="Tag"><Input maxLength={50} /></Form.Item>
          <Form.Item name="description" label="Description"><Input.TextArea rows={2} maxLength={1000} /></Form.Item>
        </Form>
      </Modal>
      <Modal open={!!preview} title={preview ? `Preview · ${preview.row.name}` : ''} footer={null} onCancel={() => setPreview(null)}>
        {preview && (
          <Space direction="vertical" style={{ width: '100%' }}>
            <Row gutter={12}>
              <Col span={8}><Statistic title="Match" value={preview.total} /></Col>
              <Col span={8}><Statistic title="Can be e-mailed" value={preview.canBeEmailed} /></Col>
              <Col span={8}><Statistic title="Without consent" value={preview.withoutConsent} /></Col>
            </Row>
            <Table size="small" rowKey="id" pagination={false} dataSource={preview.sample}
              columns={[{ title: 'Name', dataIndex: 'name' }, { title: 'E-mail', dataIndex: 'email' }, { title: 'Consent', dataIndex: 'consent', render: consentTag }]} />
            {preview.total > 10 && <Typography.Text type="secondary">Showing the first 10.</Typography.Text>}
          </Space>
        )}
      </Modal>
    </>
  );
}

/* ---------------------------------------------------------------- web forms */
function FormLink({ row, onClose }: { row: any; onClose: () => void }) {
  const url = `${window.location.origin}/f/${row.publicKey}`;
  return (
    <Modal open title={`Form link · ${row.name}`} footer={null} onCancel={onClose} width={620}>
      <Space direction="vertical" style={{ width: '100%' }}>
        <Typography.Text>Share this address, or embed it on your website:</Typography.Text>
        <Typography.Paragraph copyable code>{url}</Typography.Paragraph>
        <Typography.Paragraph copyable={{ text: `<iframe src="${url}" title="Contact us" width="100%" height="560" style="border:0"></iframe>` }}>
          <code>{`<iframe src="${url}" …></iframe>`}</code>
        </Typography.Paragraph>
        <Typography.Text type="secondary">Every submission needs the visitor to tick the consent box. Submissions create a lead, attributed to this form’s campaign, and are limited to a few attempts per visitor.</Typography.Text>
        {!row.active && <Alert type="warning" showIcon message="This form is switched off, so the link shows “not found”." />}
      </Space>
    </Modal>
  );
}

/* ---------------------------------------------------------------- page */
export default function Campaigns() {
  const [open, setOpen] = useState<string | null>(null);
  const [link, setLink] = useState<any>(null);
  const dash = useQuery({ staleTime: 0, queryKey: ['marketing-dash'], queryFn: () => api<any>('/analytics/dashboards/marketing') });
  const t = dash.data?.totals;
  const src = useQuery({ queryKey: ['lead-sources'], queryFn: () => api<Page>('/lead-sources?size=100') });
  const sources = (src.data?.items ?? []).map((s) => ({ value: s.id, label: s.name }));
  return (
    <>
      <div className="page-head"><h2>Marketing</h2></div>
      <Tabs items={[
        { key: 'c', label: 'Campaigns', children: (
          <>
            {t && (
              <>
                <div className="kpi-grid">
                  <Kpi icon={faBullhorn} tone="blue" title="Active campaigns" value={t.active} />
                  <Kpi icon={faUserPlus} tone="teal" title="Leads captured" value={t.leads} />
                  <Kpi icon={faCircleCheck} tone="purple" title="Qualified" value={t.qualified} />
                  <Kpi icon={faTrophy} tone="green" title="Deals won" value={t.wonCount} />
                  <Kpi icon={faSackDollar} tone="gold" title="Won value" value={money(t.wonAmount)} />
                  <Kpi icon={faWallet} tone="orange" title="Spent" value={money(t.spent)} />
                </div>
                <Row gutter={16} style={{ marginBottom: 16 }}>
                  <Col xs={24} md={12}><Panel icon={faFilter} title="Campaign funnel"><Funnel data={[{ label: 'Members', value: Number(t.members) }, { label: 'Sent', value: Number(t.sent) }, { label: 'Responded', value: Number(t.responded) }, { label: 'Leads', value: Number(t.leads) }, { label: 'Qualified', value: Number(t.qualified) }, { label: 'Won', value: Number(t.wonCount) }].filter((x) => x.value > 0)} /></Panel></Col>
                  <Col xs={24} md={12}><Panel icon={faChartPie} title="Leads by campaign"><HBars color="#6a4ce2" data={(dash.data?.campaigns ?? []).slice(0, 8).map((c: any) => ({ label: c.name, value: Number(c.leadCount ?? c.leads ?? 0) }))} /></Panel></Col>
                </Row>
              </>
            )}
            <ResourcePage resource="campaigns" title="Campaigns" perm="campaign" defaultSort="-createdAt" onRowOpen={(r) => setOpen(r.id)}
              filters={[{ name: 'status', label: 'Status', type: 'select', options: opts('DRAFT', 'ACTIVE', 'COMPLETED', 'CANCELLED') }, { name: 'channel', label: 'Channel', type: 'select', options: opts('EMAIL', 'SOCIAL', 'EVENT', 'WEBINAR', 'ADS', 'OTHER') }]}
              fields={[{ name: 'name', label: 'Name', type: 'text', required: true }, { name: 'channel', label: 'Channel', type: 'select', required: true, options: opts('EMAIL', 'SOCIAL', 'EVENT', 'WEBINAR', 'ADS', 'OTHER') },
                { name: 'status', label: 'Status', type: 'select', hideOnCreate: true, options: opts('DRAFT', 'ACTIVE', 'COMPLETED', 'CANCELLED'), help: 'Draft → Active → Completed. A finished campaign cannot be changed.' },
                { name: 'startDate', label: 'Start date', type: 'date' }, { name: 'endDate', label: 'End date', type: 'date' },
                { name: 'budget', label: 'Budget', type: 'number' }, { name: 'currency', label: 'Currency', type: 'text', max: 3 },
                { name: 'sourceId', label: 'Lead source', type: 'select', options: sources, help: 'Used for leads captured by this campaign’s forms.' },
                { name: 'templateId', label: 'E-mail template', type: 'ref', ref: { resource: 'email-templates', label: (r) => r.name, initial: (r) => r?.templateName } },
                { name: 'segmentId', label: 'Segment', type: 'ref', ref: { resource: 'segments', label: (r) => r.name, initial: (r) => r?.segmentName } },
                { name: 'description', label: 'Description', type: 'textarea' }]}
              columns={[{ key: 'name', title: 'Name' }, { key: 'channel', title: 'Channel' }, { key: 'status', title: 'Status', render: tag },
                { key: 'startDate', title: 'Starts', render: d }, { key: 'memberCount', title: 'Members' }, { key: 'leadCount', title: 'Leads' },
                { key: 'spent', title: 'Spent / budget', render: (v, r) => `${money(v, r.currency)}${r.budget != null ? ` / ${money(r.budget, r.currency)}` : ''}` }]} />
          </>) },
        { key: 's', label: 'Segments', children: <Segments /> },
        { key: 't', label: 'E-mail templates', children: (
          <ResourcePage resource="email-templates" title="E-mail templates" perm="campaign" defaultSort="name"
            fields={[{ name: 'name', label: 'Name', type: 'text', required: true }, { name: 'subject', label: 'Subject', type: 'text', required: true },
              { name: 'body', label: 'Body', type: 'textarea', required: true, wide: true, help: 'Merge fields: {{name}} {{first_name}} {{company}} {{email}}. {{unsubscribe_link}} is required.' },
              { name: 'active', label: 'Active', type: 'switch' }]}
            columns={[{ key: 'name', title: 'Name' }, { key: 'subject', title: 'Subject' }, { key: 'active', title: 'Active', render: (v) => (v ? 'Yes' : 'No') }]} />) },
        { key: 'f', label: 'Web forms', children: (
          <>
            <ResourcePage resource="web-forms" title="Web forms" perm="campaign" defaultSort="name"
              rowActions={(r) => <Button size="small" onClick={() => setLink(r)}>Link</Button>}
              fields={[{ name: 'name', label: 'Name', type: 'text', required: true },
                { name: 'campaignId', label: 'Campaign', type: 'ref', ref: { resource: 'campaigns', label: (r) => r.name, initial: (r) => r?.campaignName } },
                { name: 'sourceId', label: 'Lead source', type: 'select', options: sources, help: 'Defaults to the campaign’s source.' },
                { name: 'consentText', label: 'Consent text', type: 'textarea', wide: true }, { name: 'successMessage', label: 'Thank-you message', type: 'text' },
                { name: 'requirePhone', label: 'Phone number required', type: 'switch' }, { name: 'active', label: 'Active', type: 'switch' }]}
              columns={[{ key: 'name', title: 'Name' }, { key: 'campaignName', title: 'Campaign' }, { key: 'active', title: 'Active', render: (v) => (v ? 'Yes' : 'No') }]} />
            {link && <FormLink row={link} onClose={() => setLink(null)} />}
          </>) },
      ]} />
      {open && <CampaignDrawer id={open} onClose={() => setOpen(null)} />}
    </>
  );
}
