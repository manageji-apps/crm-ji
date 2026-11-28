import { useState } from 'react';
import { Navigate, Outlet, Route, Routes, useNavigate, useLocation } from 'react-router-dom';
import { Alert, App, Button, Card, Descriptions, Form, Input, Layout, Menu, Modal, Rate, Select, Space, Table, Typography } from 'antd';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, useAuth } from '../api';
import { d, dt, money, tag } from '../format';
import { SignDialog, downloadFile } from '../components/Sign';

/** The customer's own area. Everything here is served by /portal/** endpoints that are bound to the customer's company on the server. */
function PortalShell() {
  const { me, signOut } = useAuth();
  const nav = useNavigate(), loc = useLocation();
  const items = [{ key: '/portal/tickets', label: 'Support' }, { key: '/portal/quotations', label: 'Quotations' }, { key: '/portal/contracts', label: 'Contracts' }, { key: '/portal/orders', label: 'Orders' }, { key: '/security', label: 'Security' }];
  const active = items.find((i) => loc.pathname.startsWith(i.key))?.key;
  return (
    <Layout style={{ minHeight: '100vh' }}>
      <Layout.Header style={{ display: 'flex', alignItems: 'center', gap: 16 }}>
        <img src="/logo.png" alt="" style={{ height: 32 }} />
        <Menu theme="dark" mode="horizontal" selectedKeys={active ? [active] : []} items={items} onClick={(i) => nav(i.key)} style={{ flex: 1 }} />
        <span style={{ color: '#fff' }}>{me?.name} · {me?.tenant.name}</span>
        <Button size="small" onClick={signOut}>Sign out</Button>
      </Layout.Header>
      <Layout.Content style={{ padding: 20, maxWidth: 1100, margin: '0 auto', width: '100%' }}><Outlet /></Layout.Content>
    </Layout>
  );
}

function Tickets() {
  const { message } = App.useApp();
  const qc = useQueryClient();
  const { data } = useQuery({ queryKey: ['p-tickets'], queryFn: () => api<any[]>('/portal/tickets'), staleTime: 0 });
  const [open, setOpen] = useState(false), [sel, setSel] = useState<string | null>(null);
  const [form] = Form.useForm();
  return (
    <Card title="Your support tickets" extra={<Button type="primary" onClick={() => setOpen(true)}>New ticket</Button>}>
      <Table size="small" rowKey="id" dataSource={data ?? []} pagination={{ pageSize: 10 }} onRow={(r) => ({ onClick: () => setSel(r.id), style: { cursor: 'pointer' } })} columns={[
        { title: 'Ticket', dataIndex: 'number' }, { title: 'Subject', dataIndex: 'subject' }, { title: 'Status', dataIndex: 'status', render: tag }, { title: 'Priority', dataIndex: 'priority' }, { title: 'Updated', dataIndex: 'updatedAt', render: dt }]} />
      <Modal open={open} title="New ticket" onCancel={() => setOpen(false)} okText="Submit" onOk={() => form.submit()} forceRender>
        <Form form={form} layout="vertical" initialValues={{ priority: 'NORMAL' }} onFinish={async (v) => { try { await api('/portal/tickets', { body: v }); setOpen(false); form.resetFields(); qc.invalidateQueries({ queryKey: ['p-tickets'] }); message.success('Ticket created'); } catch (e) { message.error((e as Error).message); } }}>
          <Form.Item name="subject" label="Subject" rules={[{ required: true }]}><Input aria-label="subject" /></Form.Item>
          <Form.Item name="description" label="What happened?"><Input.TextArea aria-label="description" rows={4} /></Form.Item>
          <Form.Item name="priority" label="Priority"><Select options={['LOW', 'NORMAL', 'HIGH'].map((v) => ({ value: v, label: v }))} /></Form.Item>
        </Form>
      </Modal>
      {sel && <TicketView id={sel} onClose={() => setSel(null)} />}
    </Card>
  );
}

function TicketView({ id, onClose }: { id: string; onClose: () => void }) {
  const { message } = App.useApp();
  const qc = useQueryClient();
  const { data, refetch } = useQuery({ queryKey: ['p-ticket', id], queryFn: () => api<any>(`/portal/tickets/${id}`), staleTime: 0 });
  const [text, setText] = useState('');
  if (!data) return null;
  const done = ['RESOLVED', 'CLOSED'].includes(data.status);
  return (
    <Modal open title={`${data.number}: ${data.subject}`} footer={null} onCancel={onClose} width={680}>
      <p>{tag(data.status)} {data.description}</p>
      {data.comments.map((c: any, i: number) => <Card key={i} size="small" style={{ marginBottom: 8, background: c.fromCustomer ? '#f0f7ff' : '#fafafa' }}><b>{c.author}</b> <small>{dt(c.createdAt)}</small><div style={{ whiteSpace: 'pre-wrap' }}>{c.body}</div></Card>)}
      {data.status !== 'CLOSED' && <Space.Compact style={{ width: '100%' }}><Input aria-label="reply" value={text} onChange={(e) => setText(e.target.value)} placeholder="Write a reply" onPressEnter={() => document.getElementById('reply-send')?.click()} />
        <Button id="reply-send" type="primary" disabled={!text.trim()} onClick={async () => { try { await api(`/portal/tickets/${id}/comments`, { body: { body: text } }); setText(''); refetch(); qc.invalidateQueries({ queryKey: ['p-tickets'] }); } catch (e) { message.error((e as Error).message); } }}>Send</Button></Space.Compact>}
      {done && !data.feedback && <div style={{ marginTop: 12 }}>How did we do? <Rate onChange={async (v) => { try { await api(`/portal/tickets/${id}/feedback`, { body: { rating: v } }); refetch(); } catch (e) { message.error((e as Error).message); } }} /></div>}
      {data.feedback && <p style={{ marginTop: 12 }}>Thanks for your rating: <Rate disabled value={data.feedback.rating} /></p>}
    </Modal>
  );
}

function Quotations() {
  const { message } = App.useApp();
  const qc = useQueryClient();
  const { data } = useQuery({ queryKey: ['p-quotes'], queryFn: () => api<any[]>('/portal/quotations'), staleTime: 0 });
  const [sel, setSel] = useState<any>(null), [accept, setAccept] = useState(false), [reason, setReason] = useState(''), [declining, setDeclining] = useState(false);
  const open = async (id: string) => setSel(await api(`/portal/quotations/${id}`));
  const after = (r: any) => { setSel(r); setAccept(false); qc.invalidateQueries({ queryKey: ['p-quotes'] }); message.success(r.status === 'ACCEPTED' ? 'Quotation accepted' : 'Quotation declined'); };
  return (
    <Card title="Quotations sent to you">
      <Table size="small" rowKey="id" dataSource={data ?? []} pagination={false} columns={[
        { title: 'Quotation', dataIndex: 'number' }, { title: 'Name', dataIndex: 'name' }, { title: 'Status', dataIndex: 'status', render: tag }, { title: 'Valid until', dataIndex: 'validUntil', render: d },
        { title: 'Total', dataIndex: 'total', render: (v, r: any) => money(v, r.currency) }, { title: '', render: (_, r: any) => <Button size="small" onClick={() => open(r.id)}>View</Button> }]} />
      {sel && (
        <Modal open title={`${sel.number}: ${sel.name}`} footer={null} onCancel={() => setSel(null)} width={760}>
          <Table size="small" rowKey={(r: any) => r.description} pagination={false} dataSource={sel.lines} columns={[{ title: 'Item', dataIndex: 'description' }, { title: 'Qty', dataIndex: 'quantity' },
            { title: 'Unit price', dataIndex: 'unitPrice' }, { title: 'Disc %', dataIndex: 'discountPct' }, { title: 'Tax %', dataIndex: 'taxRate' }, { title: 'Total', dataIndex: 'lineTotal' }]} />
          <Descriptions size="small" column={2} style={{ marginTop: 8 }} items={[{ key: 'a', label: 'Total', children: money(sel.total, sel.currency) }, { key: 'b', label: 'Status', children: tag(sel.status) }]} />
          {sel.terms && <Typography.Paragraph type="secondary">{sel.terms}</Typography.Paragraph>}
          <Space>
            <Button onClick={() => downloadFile(`/portal/quotations/${sel.id}/pdf`, `${sel.number}.pdf`)}>Download PDF</Button>
            {sel.status === 'SENT' && <><Button type="primary" onClick={() => setAccept(true)}>Accept</Button><Button danger onClick={() => setDeclining(true)}>Decline</Button></>}
          </Space>
          <SignDialog open={accept} needAgree title="Accept this quotation" path={`/portal/quotations/${sel.id}/accept`} onClose={() => setAccept(false)} onDone={after} />
          <Modal open={declining} title="Decline quotation" onCancel={() => setDeclining(false)} okButtonProps={{ disabled: !reason.trim() }} okText="Decline"
            onOk={async () => { try { after(await api(`/portal/quotations/${sel.id}/decline`, { body: { signedBy: reason } })); setDeclining(false); } catch (e) { message.error((e as Error).message); } }}>
            <Input.TextArea aria-label="reason" rows={3} value={reason} onChange={(e) => setReason(e.target.value)} placeholder="Tell us why" />
          </Modal>
        </Modal>)}
    </Card>
  );
}

function Contracts() {
  const { message } = App.useApp();
  const qc = useQueryClient();
  const { data } = useQuery({ queryKey: ['p-contracts'], queryFn: () => api<any[]>('/portal/contracts'), staleTime: 0 });
  const [sel, setSel] = useState<any>(null), [sign, setSign] = useState(false);
  return (
    <Card title="Your contracts">
      <Table size="small" rowKey="id" dataSource={data ?? []} pagination={false} columns={[
        { title: 'Contract', dataIndex: 'number' }, { title: 'Title', dataIndex: 'title' }, { title: 'Status', dataIndex: 'status', render: (v) => (v === 'APPROVED' ? <b>{tag('AWAITING YOUR SIGNATURE')}</b> : tag(v)) },
        { title: 'Ends', dataIndex: 'endDate', render: d }, { title: 'Value', dataIndex: 'value', render: (v, r: any) => (v == null ? '' : money(v, r.currency)) },
        { title: '', render: (_, r: any) => <Button size="small" onClick={async () => setSel(await api(`/portal/contracts/${r.id}`))}>View</Button> }]} />
      {sel && (
        <Modal open title={`${sel.number}: ${sel.title}`} footer={null} onCancel={() => setSel(null)} width={720}>
          <Descriptions size="small" column={2} items={[{ key: 's', label: 'Status', children: tag(sel.status) }, { key: 'p', label: 'Period', children: `${d(sel.startDate)} to ${d(sel.endDate)}` }]} />
          <Typography.Paragraph style={{ whiteSpace: 'pre-wrap', marginTop: 12 }}>{sel.terms}</Typography.Paragraph>
          {sel.signatures?.map((s: any) => <Alert key={s.id} style={{ marginBottom: 8 }} type={s.matchesCurrentDocument ? 'success' : 'error'} showIcon message={`Signed by ${s.signerName} on ${dt(s.signedAt)}`} description={s.matchesCurrentDocument ? 'The contract is unchanged since it was signed.' : 'The contract has been changed since it was signed.'} />)}
          <Space>
            <Button onClick={() => downloadFile(`/portal/contracts/${sel.id}/pdf`, `${sel.number}.pdf`)}>Download PDF</Button>
            {sel.status === 'APPROVED' && <Button type="primary" onClick={() => setSign(true)}>Sign</Button>}
          </Space>
          <SignDialog open={sign} needAgree title="Sign this contract" path={`/portal/contracts/${sel.id}/sign`} onClose={() => setSign(false)}
            onDone={(r) => { setSel(r); setSign(false); qc.invalidateQueries({ queryKey: ['p-contracts'] }); message.success('Contract signed'); }} />
        </Modal>)}
    </Card>
  );
}

function Orders() {
  const { data } = useQuery({ queryKey: ['p-orders'], queryFn: () => api<any[]>('/portal/orders') });
  return (
    <Card title="Your orders">
      <Table size="small" rowKey="id" dataSource={data ?? []} pagination={false} columns={[{ title: 'Order', dataIndex: 'number' }, { title: 'Status', dataIndex: 'status', render: tag }, { title: 'Date', dataIndex: 'orderDate', render: d },
        { title: 'Delivery', dataIndex: 'deliveryStatus' }, { title: 'Total', dataIndex: 'total', render: (v, r: any) => money(v, r.currency) },
        { title: '', render: (_, r: any) => <Button size="small" onClick={() => downloadFile(`/portal/orders/${r.id}/pdf`, `${r.number}.pdf`)}>PDF</Button> }]} />
    </Card>
  );
}

export const portalRoutes = (Security: () => JSX.Element) => (
  <Route element={<PortalShell />}>
    <Route index element={<Navigate to="/portal/tickets" replace />} />
    <Route path="portal/tickets" element={<Tickets />} />
    <Route path="portal/quotations" element={<Quotations />} />
    <Route path="portal/contracts" element={<Contracts />} />
    <Route path="portal/orders" element={<Orders />} />
    <Route path="security" element={<Security />} />
    <Route path="*" element={<Navigate to="/portal/tickets" replace />} />
  </Route>
);
export { Routes };
