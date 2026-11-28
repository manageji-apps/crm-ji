import { downloadFile } from '../components/Sign';
import { useState } from 'react';
import { App, Alert, Button, Card, DatePicker, Descriptions, Drawer, Form, Input, InputNumber, Modal, Select, Space, Steps, Table, Tag, Typography } from 'antd';
import { DeleteOutlined, PlusOutlined } from '@ant-design/icons';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import dayjs from 'dayjs';
import { api, ApiError, Page, qs, useAuth } from '../api';
import { RefSelect } from '../components/ResourcePage';
import { d, dt, money, opts, roleLabel, tag } from '../format';

const errText = (e: unknown) => {
  const err = e as ApiError;
  return err.details?.length ? err.details.map((x) => `${x.field}: ${x.message}`).join('; ') : err.message;
};

/** Reason / comment prompt used for reject, decline. */
export function CommentModal({ formName, open, title, label, required, okText, danger, onCancel, onOk }: {
  formName: string; open: boolean; title: string; label: string; required?: boolean; okText: string; danger?: boolean; onCancel: () => void; onOk: (text: string) => Promise<void>;
}) {
  const [form] = Form.useForm();
  const [busy, setBusy] = useState(false);
  return (
    <Modal forceRender destroyOnHidden open={open} title={title} okText={okText} okButtonProps={{ danger, loading: busy }} onCancel={onCancel} onOk={() => form.submit()}>
      <Form name={`comment_${formName}`} form={form} layout="vertical" onFinish={async (v) => { setBusy(true); try { await onOk(v.text ?? ''); form.resetFields(); } finally { setBusy(false); } }}>
        <Form.Item name="text" label={label} rules={[{ required, message: 'Please enter a value' }]}><Input.TextArea rows={3} maxLength={2000} /></Form.Item>
      </Form>
    </Modal>
  );
}

const stepStatus = (s: string): 'wait' | 'process' | 'finish' | 'error' => (s === 'APPROVED' ? 'finish' : s === 'REJECTED' ? 'error' : s === 'PENDING' ? 'process' : 'wait');

export function QuoteDetail({ id, onClose, onEdit }: { id: string | null; onClose: () => void; onEdit: (q: any) => void }) {
  const { message, modal } = App.useApp();
  const qc = useQueryClient();
  const can = useAuth((s) => s.can);
  const me = useAuth((s) => s.me);
  const [ask, setAsk] = useState<null | 'reject' | 'decline'>(null);
  const q = useQuery({ queryKey: ['quotation', id], enabled: !!id, queryFn: () => api<any>(`/quotations/${id}`) });
  const path = useQuery({ queryKey: ['quotation-path', id, q.data?.version], enabled: !!id && ['DRAFT', 'REJECTED'].includes(q.data?.status), queryFn: () => api<any>(`/quotations/${id}/approval-path`) });
  const data = q.data;
  const mine = data && (can('quote.all') || data.ownerId === me?.userId) && can('quote.write');
  const refresh = () => { void qc.invalidateQueries({ queryKey: ['quotation', id] }); void qc.invalidateQueries({ queryKey: ['quotations'] }); void qc.invalidateQueries({ queryKey: ['inbox'] }); };
  const act = async (action: string, body: unknown = {}, ok?: string) => {
    try { await api(`/quotations/${id}/${action}`, { body }); if (ok) message.success(ok); refresh(); }
    catch (e) { message.error(errText(e), 6); if ((e as ApiError).status === 409) refresh(); }
  };
  const latest = data?.approvals?.[0];
  const earlier = (data?.approvals ?? []).slice(1);

  return (
    <Drawer destroyOnHidden open={!!id} width={760} onClose={onClose} title={data ? <Space>{data.number}{tag(data.status)}</Space> : 'Quotation'} loading={q.isLoading}
      extra={data && (
        <Space wrap>
          <Button onClick={() => downloadFile(`/quotations/${data.id}/pdf`, `${data.number}.pdf`)}>PDF</Button>
          {mine && ['DRAFT', 'REJECTED'].includes(data.status) && <Button onClick={() => onEdit(data)}>Edit</Button>}
          {mine && ['DRAFT', 'REJECTED'].includes(data.status) && (
            <Button type="primary" onClick={() => modal.confirm({
              title: 'Submit for approval?', okText: 'Submit',
              content: path.data?.required
                ? <>This quotation needs approval from: <b>{path.data.steps.map((s: any) => roleLabel(s.approverRole)).join(' → ')}</b>. It cannot be edited while it is waiting.</>
                : 'No approval rule applies, so it will be approved immediately.',
              onOk: () => act('submit', { version: data.version }, 'Submitted'),
            })}>Submit</Button>
          )}
          {mine && data.status === 'PENDING_APPROVAL' && <Button onClick={() => act('recall', {}, 'Recalled to draft')}>Recall</Button>}
          {data.canDecide && <Button type="primary" onClick={() => act('approve', { version: data.version }, 'Step approved')}>Approve</Button>}
          {data.canDecide && <Button danger onClick={() => setAsk('reject')}>Reject</Button>}
          {mine && data.status === 'APPROVED' && <Button type="primary" onClick={() => act('send', {}, 'Marked as sent')}>Mark as sent</Button>}
          {mine && data.status === 'SENT' && <Button type="primary" onClick={() => act('accept', {}, 'Accepted')}>Accepted</Button>}
          {mine && data.status === 'SENT' && <Button danger onClick={() => setAsk('decline')}>Declined</Button>}
          {mine && ['APPROVED', 'SENT'].includes(data.status) && <Button onClick={() => modal.confirm({ title: 'Revise this quotation?', content: 'It returns to draft and the earlier approval no longer applies; it must be approved again.', onOk: () => act('revise', {}, 'Reopened as draft') })}>Revise</Button>}
        </Space>
      )}>
      {data && (
        <>
          <Descriptions size="small" column={2} bordered>
            <Descriptions.Item label="Name" span={2}>{data.name}</Descriptions.Item>
            <Descriptions.Item label="Opportunity">{data.opportunityName}</Descriptions.Item>
            <Descriptions.Item label="Account">{data.accountName}</Descriptions.Item>
            <Descriptions.Item label="Owner">{data.ownerName}</Descriptions.Item>
            <Descriptions.Item label="Valid until">{d(data.validUntil) || '—'}</Descriptions.Item>
            {data.declineReason && <Descriptions.Item label="Decline reason" span={2}>{data.declineReason}</Descriptions.Item>}
          </Descriptions>
          {['DRAFT', 'REJECTED'].includes(data.status) && path.data?.required && (
            <Alert style={{ marginTop: 12 }} type="info" showIcon message={`Will need approval: ${path.data.steps.map((s: any) => roleLabel(s.approverRole)).join(' → ')}`} />
          )}
          <Table style={{ marginTop: 16 }} size="small" rowKey="id" pagination={false} dataSource={data.lines}
            columns={[
              { title: '#', dataIndex: 'position', width: 40 },
              { title: 'Item', dataIndex: 'description', render: (v, r: any) => <>{v}{r.sku && <><br /><small>{r.sku}</small></>}</> },
              { title: 'Qty', dataIndex: 'quantity', align: 'right' },
              { title: 'Unit price', dataIndex: 'unitPrice', align: 'right', render: (v) => money(v, data.currency) },
              { title: 'Disc.', dataIndex: 'discountPct', align: 'right', render: (v) => `${Number(v)}%` },
              { title: 'Tax', dataIndex: 'taxRate', align: 'right', render: (v) => `${Number(v)}%` },
              { title: 'Total', dataIndex: 'lineTotal', align: 'right', render: (v) => money(v, data.currency) },
            ]} />
          <div style={{ textAlign: 'right', marginTop: 8, lineHeight: 1.8 }}>
            <div>Subtotal {money(data.subtotal, data.currency)}</div>
            <div>Discount −{money(data.discountTotal, data.currency)}</div>
            <div>Tax {money(data.taxTotal, data.currency)}</div>
            <Typography.Title level={4} style={{ margin: 0 }}>Total {money(data.total, data.currency)}</Typography.Title>
          </div>
          {data.terms && <><Typography.Title level={5}>Terms</Typography.Title><p style={{ whiteSpace: 'pre-wrap' }}>{data.terms}</p></>}
          {latest && (
            <Card size="small" title={`Approval · ${latest.status}`} style={{ marginTop: 16 }} extra={<small>Submitted by {latest.submittedByName}, {dt(latest.submittedAt)}</small>}>
              {latest.steps.length === 0 ? <Typography.Text type="secondary">{latest.summary}</Typography.Text> : (
                <Steps direction="vertical" size="small" items={latest.steps.map((s: any) => ({
                  title: `Step ${s.stepNo} · ${roleLabel(s.approverRole)}`, status: stepStatus(s.status),
                  description: <>{s.ruleName && <small>Rule: {s.ruleName}<br /></small>}{s.decidedByName ? <>{s.status === 'APPROVED' ? 'Approved' : 'Rejected'} by {s.decidedByName}, {dt(s.decidedAt)}</> : s.status === 'CANCELLED' ? 'Cancelled' : 'Waiting'}{s.comment && <><br />“{s.comment}”</>}</>,
                }))} />
              )}
            </Card>
          )}
          {earlier.length > 0 && (
            <Typography.Paragraph type="secondary" style={{ marginTop: 12 }}>
              Earlier submissions: {earlier.map((a: any) => <Tag key={a.id}>{dt(a.submittedAt)} · {a.status}</Tag>)}
            </Typography.Paragraph>
          )}
        </>
      )}
      <CommentModal formName="reject" open={ask === 'reject'} title="Reject quotation" label="Reason for rejection (the owner will see this)" required okText="Reject" danger
        onCancel={() => setAsk(null)} onOk={async (t) => { setAsk(null); await act('reject', { comment: t, version: data?.version }, 'Rejected'); }} />
      <CommentModal formName="decline" open={ask === 'decline'} title="Customer declined" label="Why did the customer decline?" required okText="Mark declined" danger
        onCancel={() => setAsk(null)} onOk={async (t) => { setAsk(null); await act('decline', { reason: t }, 'Marked as declined'); }} />
    </Drawer>
  );
}

function ProductSelect({ value, onChange }: { value?: string; onChange?: (v?: string) => void }) {
  return <RefSelect value={value} onChange={onChange} resource="products" label={(r) => `${r.sku} · ${r.name}`} placeholder="Product (optional)" />;
}

function QuoteForm({ open, quote, onClose, onSaved }: { open: boolean; quote: any | null; onClose: () => void; onSaved: (q: any) => void }) {
  const { message } = App.useApp();
  const [form] = Form.useForm();
  const [busy, setBusy] = useState(false);
  const editing = !!quote;
  const lines = Form.useWatch('lines', form) as any[] | undefined;
  const estimate = (lines ?? []).reduce((t, l) => {
    if (!l?.quantity || l.unitPrice == null) return t;
    const g = l.quantity * l.unitPrice, n = g * (1 - (l.discountPct ?? 0) / 100);
    return t + n * (1 + (l.taxRate ?? 0) / 100);
  }, 0);
  const initial = quote ? {
    name: quote.name, opportunityId: quote.opportunityId, currency: quote.currency?.trim(), validUntil: quote.validUntil ? dayjs(quote.validUntil) : undefined, terms: quote.terms, notes: quote.notes,
    lines: quote.lines.map((l: any) => ({ productId: l.productId, description: l.description, quantity: Number(l.quantity), unitPrice: Number(l.unitPrice), discountPct: Number(l.discountPct), taxRate: Number(l.taxRate) })),
  } : { currency: 'INR', lines: [{ quantity: 1, discountPct: 0 }] };

  const save = async (v: any) => {
    setBusy(true);
    const body = {
      name: v.name, opportunityId: v.opportunityId, currency: v.currency, validUntil: v.validUntil ? v.validUntil.format('YYYY-MM-DD') : undefined, terms: v.terms, notes: v.notes,
      lines: (v.lines ?? []).map((l: any) => ({ productId: l.productId || undefined, description: l.description || undefined, quantity: l.quantity, unitPrice: l.unitPrice ?? undefined, discountPct: l.discountPct ?? 0, taxRate: l.taxRate ?? undefined })),
      ...(editing ? { version: quote.version } : {}),
    };
    try {
      const saved = await api<any>(editing ? `/quotations/${quote.id}` : '/quotations', { method: editing ? 'PUT' : 'POST', body });
      message.success(editing ? 'Quotation updated' : `Quotation ${saved.number} created`);
      onSaved(saved);
    } catch (e) { message.error(errText(e), 6); } finally { setBusy(false); }
  };

  return (
    <Modal forceRender destroyOnHidden open={open} width={900} title={editing ? `Edit ${quote.number}` : 'New quotation'} okText="Save draft" onCancel={onClose} okButtonProps={{ loading: busy }} onOk={() => form.submit()}>
      <Form name="quote" form={form} layout="vertical" initialValues={initial} onFinish={save} key={quote?.id ?? 'new'}>
        <Space align="start" wrap style={{ width: '100%' }}>
          <Form.Item name="name" label="Title" rules={[{ required: true }]} style={{ width: 300 }}><Input maxLength={200} /></Form.Item>
          {editing
            ? <Form.Item label="Opportunity" style={{ width: 280 }}><Input disabled value={quote.opportunityName} /></Form.Item>
            : <Form.Item name="opportunityId" label="Opportunity" rules={[{ required: true }]} style={{ width: 280 }}><RefSelect resource="opportunities" label={(r) => r.name} /></Form.Item>}
          <Form.Item name="currency" label="Currency" style={{ width: 90 }}><Input maxLength={3} /></Form.Item>
          <Form.Item name="validUntil" label="Valid until"><DatePicker /></Form.Item>
        </Space>
        <Typography.Title level={5}>Lines</Typography.Title>
        <Form.List name="lines">
          {(fields, { add, remove }) => (
            <>
              {fields.map((f) => (
                <Space key={f.key} align="start" wrap style={{ display: 'flex', marginBottom: 4 }}>
                  <Form.Item name={[f.name, 'productId']} style={{ width: 200, marginBottom: 4 }}><ProductSelect /></Form.Item>
                  <Form.Item name={[f.name, 'description']} style={{ width: 200, marginBottom: 4 }}><Input placeholder="Description" maxLength={500} /></Form.Item>
                  <Form.Item name={[f.name, 'quantity']} rules={[{ required: true }]} style={{ marginBottom: 4 }}><InputNumber min={0.001} placeholder="Qty" style={{ width: 80 }} /></Form.Item>
                  <Form.Item name={[f.name, 'unitPrice']} style={{ marginBottom: 4 }}><InputNumber min={0} placeholder="Price" style={{ width: 110 }} /></Form.Item>
                  <Form.Item name={[f.name, 'discountPct']} style={{ marginBottom: 4 }}><InputNumber min={0} max={100} suffix="%" placeholder="Disc" style={{ width: 90 }} /></Form.Item>
                  <Form.Item name={[f.name, 'taxRate']} style={{ marginBottom: 4 }}><InputNumber min={0} max={100} suffix="%" placeholder="Tax" style={{ width: 90 }} /></Form.Item>
                  <Button type="text" danger icon={<DeleteOutlined />} aria-label="Remove line" onClick={() => remove(f.name)} />
                </Space>
              ))}
              <Button icon={<PlusOutlined />} onClick={() => add({ quantity: 1, discountPct: 0 })}>Add line</Button>
            </>
          )}
        </Form.List>
        <Typography.Paragraph type="secondary" style={{ marginTop: 8 }}>
          Leave the price empty to use the product's price-book / list price and tax rate. Final totals are always calculated by the server{estimate > 0 && <> (estimate for priced lines: {money(estimate, form.getFieldValue('currency'))})</>}.
        </Typography.Paragraph>
        <Form.Item name="terms" label="Terms"><Input.TextArea rows={2} maxLength={4000} /></Form.Item>
        <Form.Item name="notes" label="Internal notes"><Input.TextArea rows={2} maxLength={4000} /></Form.Item>
      </Form>
    </Modal>
  );
}

export default function Quotations() {
  const can = useAuth((s) => s.can);
  const qc = useQueryClient();
  const [page, setPage] = useState(0), [status, setStatus] = useState<string>(), [text, setText] = useState('');
  const [open, setOpen] = useState<string | null>(null), [form, setForm] = useState<{ quote: any | null } | null>(null);
  const { data, isFetching } = useQuery({ queryKey: ['quotations', page, status, text], queryFn: () => api<Page>(`/quotations${qs({ page, size: 20, status, q: text })}`) });
  return (
    <>
      <div className="page-head">
        <h2>Quotations</h2>
        <Space>
          <Input.Search allowClear placeholder="Number or title" style={{ width: 220 }} onSearch={(v) => { setText(v); setPage(0); }} />
          <Select allowClear placeholder="Status" style={{ width: 190 }} value={status} onChange={(v) => { setStatus(v); setPage(0); }}
            options={opts('DRAFT', 'PENDING_APPROVAL', 'APPROVED', 'REJECTED', 'SENT', 'ACCEPTED', 'DECLINED')} />
          {can('quote.write') && <Button type="primary" icon={<PlusOutlined />} onClick={() => setForm({ quote: null })}>New quotation</Button>}
        </Space>
      </div>
      <Table rowKey="id" size="middle" loading={isFetching} dataSource={data?.items} onRow={(r) => ({ onClick: () => setOpen(r.id), style: { cursor: 'pointer' } })}
        pagination={{ current: page + 1, pageSize: 20, total: data?.total, onChange: (p) => setPage(p - 1), showSizeChanger: false }}
        columns={[
          { title: 'Number', dataIndex: 'number' }, { title: 'Title', dataIndex: 'name' }, { title: 'Account', dataIndex: 'accountName' },
          { title: 'Total', dataIndex: 'total', align: 'right', render: (v, r: any) => money(v, r.currency) },
          { title: 'Max disc.', dataIndex: 'maxDiscountPct', align: 'right', render: (v) => `${Number(v)}%` },
          { title: 'Status', dataIndex: 'status', render: tag }, { title: 'Owner', dataIndex: 'ownerName' }, { title: 'Valid until', dataIndex: 'validUntil', render: d },
        ]} />
      <QuoteDetail id={open} onClose={() => setOpen(null)} onEdit={(q) => { setForm({ quote: q }); }} />
      <QuoteForm open={!!form} quote={form?.quote ?? null} onClose={() => setForm(null)}
        onSaved={(saved) => { setForm(null); void qc.invalidateQueries({ queryKey: ['quotations'] }); void qc.invalidateQueries({ queryKey: ['quotation', saved.id] }); setOpen(saved.id); }} />
    </>
  );
}
