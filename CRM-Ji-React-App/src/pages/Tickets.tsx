import { useState } from 'react';
import { faChartPie, faFaceSmile, faFlag, faHourglassHalf, faInbox, faStopwatch, faTriangleExclamation, faUserSlash } from '@fortawesome/free-solid-svg-icons';
import { Donut, HBars, Kpi, Panel } from '../components/Viz';
import { App, Button, Card, Checkbox, Col, Descriptions, Drawer, Empty, Form, Input, Modal, Rate, Row, Segmented, Select, Space, Statistic, Table, Tabs, Tag, Timeline, Typography, Upload } from 'antd';
import { PlusOutlined, UploadOutlined } from '@ant-design/icons';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import dayjs from 'dayjs';
import relativeTime from 'dayjs/plugin/relativeTime';
import { api, ApiError, Page, qs, useAuth } from '../api';
import { RefSelect, useUsers } from '../components/ResourcePage';
import { dt, opts, tag } from '../format';
import AiAssist from '../components/AiAssist';

dayjs.extend(relativeTime);

const errText = (e: unknown) => {
  const err = e as ApiError;
  return err.details?.length ? err.details.map((x) => `${x.field}: ${x.message}`).join('; ') : err.message;
};
const SLA_COLOUR: Record<string, string> = { OK: 'green', AT_RISK: 'orange', BREACHED: 'red', PAUSED: 'blue', MET: 'green', MET_LATE: 'volcano', NONE: 'default' };
const SLA_TEXT: Record<string, string> = { OK: 'On track', AT_RISK: 'At risk', BREACHED: 'Breached', PAUSED: 'Paused', MET: 'Met', MET_LATE: 'Met late', NONE: 'No SLA' };
const slaTag = (c: any) => c && <Tag color={SLA_COLOUR[c.state]}>{SLA_TEXT[c.state]}{c.dueAt && ['OK', 'AT_RISK', 'BREACHED'].includes(c.state) ? ` · ${dayjs(c.dueAt).fromNow()}` : ''}</Tag>;

/** Small prompt used for pause reasons, resolutions and similar single-text actions. */
function TextPrompt({ name, open, title, label, okText, extra, onCancel, onOk }: {
  name: string; open: boolean; title: string; label: string; okText: string; extra?: { name: string; label: string }; onCancel: () => void; onOk: (v: any) => Promise<void>;
}) {
  const [form] = Form.useForm();
  const [busy, setBusy] = useState(false);
  return (
    <Modal forceRender destroyOnHidden open={open} title={title} okText={okText} okButtonProps={{ loading: busy }} onCancel={onCancel} onOk={() => form.submit()}>
      <Form name={`ticket_${name}`} form={form} layout="vertical" onFinish={async (v) => { setBusy(true); try { await onOk(v); form.resetFields(); } finally { setBusy(false); } }}>
        <Form.Item name="text" label={label} rules={[{ required: true, message: 'Please enter a value' }]}><Input.TextArea rows={3} maxLength={8000} /></Form.Item>
        {extra && <Form.Item name="extra" label={extra.label}><Input maxLength={200} /></Form.Item>}
      </Form>
    </Modal>
  );
}

function TicketDetail({ id, onClose }: { id: string | null; onClose: () => void }) {
  const { message } = App.useApp();
  const qc = useQueryClient();
  const can = useAuth((s) => s.can);
  const users = useUsers().data?.items ?? [];
  const t = useQuery({ queryKey: ['ticket', id], enabled: !!id, queryFn: () => api<any>(`/tickets/${id}`) });
  const [ask, setAsk] = useState<null | 'pending' | 'hold' | 'resolve'>(null);
  const [assign, setAssign] = useState(false), [rate, setRate] = useState(false);
  const [commentForm] = Form.useForm(), [assignForm] = Form.useForm(), [rateForm] = Form.useForm();
  const data = t.data;
  const refresh = () => { void qc.invalidateQueries({ queryKey: ['ticket', id] }); void qc.invalidateQueries({ queryKey: ['tickets'] }); void qc.invalidateQueries({ queryKey: ['support-dashboard'] }); };
  const act = async (path: string, body: unknown, ok?: string) => {
    try { await api(`/tickets/${id}/${path}`, { body }); if (ok) message.success(ok); refresh(); return true; }
    catch (e) { message.error(errText(e), 6); if ((e as ApiError).status === 409) refresh(); return false; }
  };
  const download = async (r: any) => {
    try { const blob: Blob = await api(`/documents/${r.id}/download`); const a = document.createElement('a'); a.href = URL.createObjectURL(blob); a.download = r.name; a.click(); URL.revokeObjectURL(a.href); }
    catch (e) { message.error((e as Error).message); }
  };
  const closed = data?.status === 'CLOSED', done = ['RESOLVED', 'CLOSED'].includes(data?.status);

  return (
    <Drawer destroyOnHidden open={!!id} width={820} onClose={onClose} loading={t.isLoading} title={data ? <Space>{data.number}{tag(data.status)}{tag(data.priority)}</Space> : 'Ticket'}
      extra={data && (
        <Space wrap>
          {data.canTake && !data.assigneeId && <Button type="primary" onClick={() => act('assign', { assigneeId: useAuth.getState().me?.userId }, 'Assigned to you')}>Take it</Button>}
          {can('ticket.all') && !closed && <Button onClick={() => { assignForm.resetFields(); setAssign(true); }}>Assign…</Button>}
          {data.canWork && ['NEW', 'OPEN'].includes(data.status) && <Button onClick={() => setAsk('pending')}>Pending customer</Button>}
          {data.canWork && ['NEW', 'OPEN'].includes(data.status) && <Button onClick={() => setAsk('hold')}>On hold</Button>}
          {data.canWork && ['PENDING_CUSTOMER', 'ON_HOLD', 'NEW'].includes(data.status) && <Button onClick={() => act('status', { status: 'OPEN' }, 'Back to open')}>{data.status === 'NEW' ? 'Start work' : 'Resume'}</Button>}
          {data.canWork && !done && <Button type="primary" onClick={() => setAsk('resolve')}>Resolve</Button>}
          {data.canWork && data.status === 'RESOLVED' && <Button onClick={() => act('status', { status: 'OPEN' }, 'Reopened')}>Reopen</Button>}
          {data.canWork && data.status === 'RESOLVED' && <Button onClick={() => act('status', { status: 'CLOSED' }, 'Closed')}>Close</Button>}
          {data.canWork && done && !data.feedback && <Button onClick={() => { rateForm.resetFields(); setRate(true); }}>Record feedback</Button>}
          {can('ticket.all') && closed && <Button onClick={() => act('status', { status: 'OPEN' }, 'Reopened')}>Reopen</Button>}
        </Space>
      )}>
      {data && (
        <>
          <Typography.Title level={4} style={{ marginTop: 0 }}>{data.subject}</Typography.Title>
          <Descriptions size="small" column={3} bordered>
            <Descriptions.Item label="Requester">{data.contactName ?? data.requesterName ?? data.requesterEmail}</Descriptions.Item>
            <Descriptions.Item label="Account">{data.accountName ?? '—'}</Descriptions.Item>
            <Descriptions.Item label="Channel">{data.channel}</Descriptions.Item>
            <Descriptions.Item label="Assignee">{data.assigneeName ?? <Tag>Unassigned</Tag>}</Descriptions.Item>
            <Descriptions.Item label="Queue">{data.queueName ?? '—'}</Descriptions.Item>
            <Descriptions.Item label="Category">{data.categoryName ?? '—'}</Descriptions.Item>
            <Descriptions.Item label="Product">{data.productName ?? '—'}</Descriptions.Item>
            <Descriptions.Item label="Created">{dt(data.createdAt)}</Descriptions.Item>
            <Descriptions.Item label="Requester e-mail">{data.requesterEmail ?? '—'}</Descriptions.Item>
          </Descriptions>
          {data.description && <p style={{ whiteSpace: 'pre-wrap', marginTop: 12 }}>{data.description}</p>}
          <Card size="small" style={{ margin: '12px 0' }} title="Service level">
            <Row gutter={16}>
              <Col span={12}><b>First response</b><br />{slaTag(data.sla.response)}<br /><small>{data.sla.response.dueAt ? `Due ${dt(data.sla.response.dueAt)}` : 'No target'}{data.firstResponseAt && ` · replied ${dt(data.firstResponseAt)}`}</small></Col>
              <Col span={12}><b>Resolution</b><br />{slaTag(data.sla.resolution)}<br /><small>{data.sla.resolution.dueAt ? `Due ${dt(data.sla.resolution.dueAt)}` : 'No target'}{data.resolvedAt && ` · resolved ${dt(data.resolvedAt)}`}{data.sla.pausedMinutes > 0 && ` · ${data.sla.pausedMinutes} min paused`}</small></Col>
            </Row>
            {data.escalations.length > 0 && <div style={{ marginTop: 8 }}>{data.escalations.map((e: any) => <Tag key={e.kind} color={e.kind.endsWith('BREACH') ? 'red' : 'orange'}>{e.kind.replace(/_/g, ' ').toLowerCase()} · {dt(e.createdAt)}</Tag>)}</div>}
          </Card>
          {data.resolution && <Card size="small" style={{ marginBottom: 12 }} title="Resolution">{data.resolution}{data.closureReason && <><br /><small>Reason: {data.closureReason}</small></>}</Card>}
          {data.feedback && <Card size="small" style={{ marginBottom: 12 }} title="Customer feedback"><Rate disabled value={data.feedback.rating} />{data.feedback.comment && <p>{data.feedback.comment}</p>}</Card>}
          <Tabs items={[
            { key: 'c', label: `Conversation (${data.comments.length})`, children: (
              <>
                {data.comments.length === 0 ? <Empty description="No messages yet" /> : (
                  <Timeline items={data.comments.map((c: any) => ({
                    color: c.internal ? 'gold' : c.fromCustomer ? 'green' : 'blue',
                    children: <><b>{c.fromCustomer ? 'Customer' : c.authorName}</b> {c.internal && <Tag color="gold">Internal note</Tag>}{c.fromCustomer && <Tag color="green">Customer reply</Tag>} <small>{dt(c.createdAt)}</small>
                      <div style={{ whiteSpace: 'pre-wrap' }}>{c.body}</div></>,
                  }))} />
                )}
                {data.canWork && !closed && (
                  <Form name="ticket_comment" form={commentForm} layout="vertical" onFinish={async (v) => { if (await act('comments', { body: v.body, internal: !!v.internal, fromCustomer: !!v.fromCustomer })) commentForm.resetFields(); }}>
                    <Form.Item name="body" rules={[{ required: true, message: 'Write a message' }]}><Input.TextArea rows={3} placeholder="Reply to the customer, or leave an internal note" maxLength={8000} /></Form.Item>
                    <Space>
                      <Form.Item name="internal" valuePropName="checked" noStyle><Checkbox>Internal note</Checkbox></Form.Item>
                      <Form.Item name="fromCustomer" valuePropName="checked" noStyle><Checkbox>Log as customer reply</Checkbox></Form.Item>
                      <Button type="primary" htmlType="submit">Send</Button>
                    </Space>
                  </Form>
                )}
              </>) },
            ...(can('ai.use') ? [{ key: 'ai', label: 'AI assistant', children: <AiAssist entity="TICKET" id={data.id} canDraft /> }] : []),
            { key: 'h', label: 'History', children: (
              <Timeline items={[...data.history.map((h: any) => ({ children: <>{h.fromStatus ? `${h.fromStatus} → ` : ''}<b>{h.toStatus}</b> <small>by {h.changedByName ?? 'system'}, {dt(h.changedAt)}</small>{h.note && <div style={{ color: '#666' }}>{h.note}</div>}</> })),
                ...data.pauses.map((p: any) => ({ color: 'blue', children: <>SLA paused ({p.status.replace(/_/g, ' ').toLowerCase()}): {p.reason} <small>{dt(p.pausedAt)}{p.resumedAt ? ` → ${dt(p.resumedAt)} (${p.countedMinutes} min counted)` : ' (still paused)'}</small></> }))]} />) },
            { key: 'd', label: `Attachments (${data.documents.length})`, children: (
              <>
                {data.canWork && !closed && (
                  <Upload showUploadList={false} customRequest={async ({ file, onSuccess, onError }) => {
                    const form = new FormData(); form.append('file', file as Blob); form.append('visibility', 'TENANT'); form.append('ticketId', id!);
                    try { await api('/documents', { form }); message.success('Attached'); refresh(); onSuccess?.({}); } catch (e) { message.error(errText(e), 6); onError?.(e as Error); }
                  }}><Button icon={<UploadOutlined />} style={{ marginBottom: 8 }}>Attach a file</Button></Upload>
                )}
                <Table size="small" rowKey="id" pagination={false} dataSource={data.documents} locale={{ emptyText: 'No attachments' }}
                  columns={[{ title: 'File', dataIndex: 'name', render: (v, r: any) => <a onClick={() => download(r)}>{v}</a> }, { title: 'Added', dataIndex: 'createdAt', render: dt }]} />
              </>) },
          ]} />
        </>
      )}
      <TextPrompt name="pending" open={ask === 'pending'} title="Waiting for the customer" label="What are you waiting for? (the service clock pauses)" okText="Pause clock"
        onCancel={() => setAsk(null)} onOk={async (v) => { if (await act('status', { status: 'PENDING_CUSTOMER', note: v.text }, 'Waiting for customer')) setAsk(null); }} />
      <TextPrompt name="hold" open={ask === 'hold'} title="Put on hold" label="Why is it on hold? (the service clock pauses)" okText="Put on hold"
        onCancel={() => setAsk(null)} onOk={async (v) => { if (await act('status', { status: 'ON_HOLD', note: v.text }, 'On hold')) setAsk(null); }} />
      <TextPrompt name="resolve" open={ask === 'resolve'} title="Resolve ticket" label="What was done to fix it?" okText="Resolve" extra={{ name: 'extra', label: 'Closure reason (optional)' }}
        onCancel={() => setAsk(null)} onOk={async (v) => { if (await act('resolve', { resolution: v.text, closureReason: v.extra }, 'Resolved')) setAsk(null); }} />
      <Modal forceRender destroyOnHidden open={assign} title="Assign ticket" okText="Assign" onCancel={() => setAssign(false)} onOk={() => assignForm.submit()}>
        <Form name="ticket_assign" form={assignForm} layout="vertical" onFinish={async (v) => { if (await act('assign', { assigneeId: v.assigneeId, queueId: v.queueId, reason: v.reason }, 'Assigned')) setAssign(false); }}>
          <Form.Item name="assigneeId" label="Agent"><Select allowClear showSearch optionFilterProp="label" options={users.map((u: any) => ({ value: u.id, label: u.fullName }))} /></Form.Item>
          <Form.Item name="queueId" label="Queue"><RefSelect resource="ticket-queues" label={(r) => r.name} /></Form.Item>
          <Form.Item name="reason" label="Reason"><Input maxLength={500} /></Form.Item>
        </Form>
      </Modal>
      <Modal forceRender destroyOnHidden open={rate} title="Customer feedback" okText="Save" onCancel={() => setRate(false)} onOk={() => rateForm.submit()}>
        <Form name="ticket_rate" form={rateForm} layout="vertical" onFinish={async (v) => { if (await act('feedback', { rating: v.rating, comment: v.comment }, 'Feedback recorded')) setRate(false); }}>
          <Form.Item name="rating" label="How satisfied was the customer?" rules={[{ required: true, message: 'Choose a rating' }]}><Rate /></Form.Item>
          <Form.Item name="comment" label="Comment"><Input.TextArea rows={2} maxLength={2000} /></Form.Item>
        </Form>
      </Modal>
    </Drawer>
  );
}

function NewTicket({ open, onClose, onCreated }: { open: boolean; onClose: () => void; onCreated: (id: string) => void }) {
  const { message } = App.useApp();
  const [form] = Form.useForm();
  const [busy, setBusy] = useState(false);
  const categories = useQuery({ queryKey: ['ticket-categories'], queryFn: () => api<Page>('/ticket-categories?size=200&active=true') });
  const queues = useQuery({ queryKey: ['ticket-queues'], queryFn: () => api<Page>('/ticket-queues?size=200&active=true') });
  const save = async (v: any) => {
    setBusy(true);
    try {
      const r = await api<any>('/tickets', { body: { ...v, requesterName: v.requesterName || undefined, requesterEmail: v.requesterEmail || undefined } });
      message.success(`Ticket ${r.number} created`); form.resetFields(); onCreated(r.id);
    } catch (e) { message.error(errText(e), 6); } finally { setBusy(false); }
  };
  return (
    <Modal forceRender destroyOnHidden open={open} width={720} title="New ticket" okText="Create ticket" okButtonProps={{ loading: busy }} onCancel={onClose} onOk={() => form.submit()}>
      <Form name="ticket_new" form={form} layout="vertical" initialValues={{ priority: 'NORMAL', channel: 'CRM' }} onFinish={save}>
        <Form.Item name="subject" label="Subject" rules={[{ required: true }]}><Input maxLength={300} /></Form.Item>
        <Space align="start" wrap style={{ width: '100%' }}>
          <Form.Item name="priority" label="Priority" style={{ width: 150 }}><Select options={opts('LOW', 'NORMAL', 'HIGH', 'URGENT')} /></Form.Item>
          <Form.Item name="channel" label="Channel" style={{ width: 150 }}><Select options={opts('CRM', 'PHONE', 'EMAIL', 'PORTAL', 'API')} /></Form.Item>
          <Form.Item name="categoryId" label="Category" style={{ width: 200 }}><Select allowClear options={(categories.data?.items ?? []).map((c: any) => ({ value: c.id, label: c.name }))} /></Form.Item>
          <Form.Item name="queueId" label="Queue" style={{ width: 200 }}><Select allowClear options={(queues.data?.items ?? []).map((c: any) => ({ value: c.id, label: c.name }))} /></Form.Item>
        </Space>
        <Space align="start" wrap style={{ width: '100%' }}>
          <Form.Item name="accountId" label="Account" style={{ width: 330 }}><RefSelect resource="accounts" label={(r) => r.name} /></Form.Item>
          <Form.Item name="contactId" label="Contact" style={{ width: 330 }}><RefSelect resource="contacts" label={(r) => `${r.firstName ?? ''} ${r.lastName}`.trim()} /></Form.Item>
        </Space>
        <Space align="start" wrap style={{ width: '100%' }}>
          <Form.Item name="requesterName" label="Requester name (if not a contact)" style={{ width: 330 }}><Input maxLength={200} /></Form.Item>
          <Form.Item name="requesterEmail" label="Requester e-mail" style={{ width: 330 }}><Input maxLength={254} /></Form.Item>
        </Space>
        <Form.Item name="productId" label="Product"><RefSelect resource="products" label={(r) => `${r.sku} · ${r.name}`} /></Form.Item>
        <Form.Item name="description" label="Description"><Input.TextArea rows={4} maxLength={8000} /></Form.Item>
      </Form>
    </Modal>
  );
}

export default function Tickets() {
  const can = useAuth((s) => s.can);
  const qc = useQueryClient();
  const [page, setPage] = useState(0), [view, setView] = useState('open'), [status, setStatus] = useState<string>(), [priority, setPriority] = useState<string>(), [text, setText] = useState('');
  const [open, setOpen] = useState<string | null>(null), [creating, setCreating] = useState(false);
  const filter: Record<string, unknown> = view === 'open' ? { open: true } : view === 'mine' ? { mine: true, open: true } : view === 'unassigned' ? { unassigned: true, open: true }
    : view === 'risk' ? { atRisk: true } : view === 'breached' ? { breached: true } : {};
  const params = { page, size: 20, status, priority, q: text, sort: view === 'all' ? undefined : 'dueAt', ...filter };
  const { data, isFetching } = useQuery({ queryKey: ['tickets', params], queryFn: () => api<Page>(`/tickets${qs(params)}`) });
  const dash = useQuery({ queryKey: ['support-dashboard'], queryFn: () => api<any>('/analytics/dashboards/support') });
  const d = dash.data;
  return (
    <>
      <div className="page-head">
        <h2>Support tickets</h2>
        <Space wrap>
          <Input.Search allowClear placeholder="Number, subject, requester" style={{ width: 230 }} onSearch={(v) => { setText(v); setPage(0); }} />
          <Select allowClear placeholder="Status" style={{ width: 160 }} onChange={(v) => { setStatus(v); setPage(0); }} options={opts('NEW', 'OPEN', 'PENDING_CUSTOMER', 'ON_HOLD', 'RESOLVED', 'CLOSED')} />
          <Select allowClear placeholder="Priority" style={{ width: 120 }} onChange={(v) => { setPriority(v); setPage(0); }} options={opts('LOW', 'NORMAL', 'HIGH', 'URGENT')} />
          {can('ticket.write') && <Button type="primary" icon={<PlusOutlined />} onClick={() => setCreating(true)}>New ticket</Button>}
        </Space>
      </div>
      {d && (
        <>
          <div className="kpi-grid">
            <Kpi icon={faInbox} tone="blue" title="Open" value={d.open} sub={`${d.resolved30d ?? 0} resolved in 30d`} />
            <Kpi icon={faUserSlash} tone="orange" title="Unassigned" value={d.unassigned} />
            <Kpi icon={faHourglassHalf} tone={d.atRisk ? 'gold' : 'teal'} title="At risk" value={d.atRisk} />
            <Kpi icon={faTriangleExclamation} tone={d.breached ? 'red' : 'green'} title="Breached" value={d.breached} />
            <Kpi icon={faStopwatch} tone="purple" title="Avg first reply (30d)" value={d.avgFirstResponseMin != null ? `${d.avgFirstResponseMin} min` : '—'} />
            <Kpi icon={faFaceSmile} tone="green" title="Satisfaction" value={d.satisfaction?.average != null ? `${d.satisfaction.average} / 5` : '—'} sub={`${d.satisfaction?.responses ?? 0} responses`} />
          </div>
          <Row gutter={16} style={{ marginBottom: 16 }}>
            <Col xs={24} md={12}><Panel icon={faChartPie} title="Tickets by status"><Donut data={(d.byStatus ?? []).map((r: any) => ({ label: r.status, value: Number(r.count) }))} /></Panel></Col>
            <Col xs={24} md={12}><Panel icon={faFlag} title="Open tickets by priority"><HBars color="#f47230" data={(d.byPriority ?? []).map((r: any) => ({ label: r.priority, value: Number(r.count) }))} /></Panel></Col>
          </Row>
        </>
      )}
      <Segmented style={{ marginBottom: 12 }} value={view} onChange={(v) => { setView(String(v)); setPage(0); }}
        options={[{ value: 'open', label: 'Open' }, { value: 'mine', label: 'Mine' }, { value: 'unassigned', label: 'Unassigned' }, { value: 'risk', label: 'At risk' }, { value: 'breached', label: 'Breached' }, { value: 'all', label: 'All' }]} />
      <Table rowKey="id" size="middle" loading={isFetching} dataSource={data?.items} onRow={(r) => ({ onClick: () => setOpen(r.id), style: { cursor: 'pointer' } })} scroll={{ x: 'max-content' }}
        pagination={{ current: page + 1, pageSize: 20, total: data?.total, onChange: (p) => setPage(p - 1), showSizeChanger: false, showTotal: (t) => `${t} tickets` }}
        columns={[
          { title: 'Ticket', dataIndex: 'number' }, { title: 'Subject', dataIndex: 'subject', ellipsis: true, width: 280 },
          { title: 'Priority', dataIndex: 'priority', render: tag }, { title: 'Status', dataIndex: 'status', render: tag },
          { title: 'Resolution SLA', render: (_, r: any) => slaTag(r.sla.resolution) },
          { title: 'Assignee', dataIndex: 'assigneeName', render: (v) => v ?? <Tag>Unassigned</Tag> }, { title: 'Account', dataIndex: 'accountName' },
          { title: 'Created', dataIndex: 'createdAt', render: dt },
        ]} />
      <TicketDetail id={open} onClose={() => setOpen(null)} />
      <NewTicket open={creating} onClose={() => setCreating(false)} onCreated={(id) => { setCreating(false); void qc.invalidateQueries({ queryKey: ['tickets'] }); void qc.invalidateQueries({ queryKey: ['support-dashboard'] }); setOpen(id); }} />
    </>
  );
}
