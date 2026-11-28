import { useState } from 'react';
import { Alert, App, Button, Card, Form, Input, Modal, Select, Space, Table, Tabs, Tag } from 'antd';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { api } from '../api';
import { dt, tag } from '../format';
import { RefSelect } from '../components/ResourcePage';

const PERMS = ['lead.read', 'lead.write', 'account.read', 'account.write', 'contact.read', 'contact.write', 'opportunity.read', 'opportunity.write', 'ticket.read', 'ticket.write',
  'quote.read', 'order.read', 'order.write', 'contract.read', 'subscription.read', 'channel.send', 'channel.read', 'report.read'];

function Secret({ title, value, note, onClose }: { title: string; value: string | null; note: string; onClose: () => void }) {
  return (
    <Modal open={!!value} title={title} footer={<Button type="primary" onClick={onClose}>I have copied it</Button>} closable={false} maskClosable={false}>
      <Alert type="warning" showIcon message={note} style={{ marginBottom: 12 }} />
      <Input.TextArea aria-label="secret" readOnly rows={2} value={value ?? ''} onFocus={(e) => e.target.select()} />
    </Modal>
  );
}

function ApiKeys() {
  const { message } = App.useApp();
  const qc = useQueryClient();
  const { data } = useQuery({ queryKey: ['api-keys'], queryFn: () => api<any[]>('/integration/api-keys') });
  const [open, setOpen] = useState(false), [secret, setSecret] = useState<string | null>(null);
  const [form] = Form.useForm();
  const create = useMutation({
    mutationFn: (v: any) => api('/integration/api-keys', { body: v }),
    onSuccess: (r: any) => { setOpen(false); form.resetFields(); setSecret(r.key); qc.invalidateQueries({ queryKey: ['api-keys'] }); }, onError: (e: Error) => message.error(e.message),
  });
  return (
    <Card extra={<Button type="primary" onClick={() => setOpen(true)}>New API key</Button>}>
      <p>Send the key in the <code>X-API-Key</code> header. A key holds only the permissions you give it and cannot manage keys or webhooks.</p>
      <Table size="small" rowKey="id" dataSource={data ?? []} pagination={false} columns={[
        { title: 'Name', dataIndex: 'name' }, { title: 'Key', dataIndex: 'keyPrefix', render: (v) => `crmk_${v}_…` }, { title: 'Permissions', dataIndex: 'permissions', render: (v: string[]) => v.map((p) => <Tag key={p}>{p}</Tag>) },
        { title: 'Last used', dataIndex: 'lastUsedAt', render: (v) => (v ? dt(v) : 'never') }, { title: 'Status', dataIndex: 'active', render: (v) => (v ? tag('ACTIVE') : tag('REVOKED')) },
        { title: '', render: (_, r: any) => r.active && <Button size="small" danger onClick={async () => { try { await api(`/integration/api-keys/${r.id}`, { method: 'DELETE' }); qc.invalidateQueries({ queryKey: ['api-keys'] }); } catch (e) { message.error((e as Error).message); } }}>Revoke</Button> }]} />
      <Modal open={open} title="New API key" onCancel={() => setOpen(false)} onOk={() => form.submit()} okText="Create" confirmLoading={create.isPending} forceRender>
        <Form form={form} layout="vertical" onFinish={(v) => create.mutate(v)}>
          <Form.Item name="name" label="Name" rules={[{ required: true }]}><Input aria-label="name" /></Form.Item>
          <Form.Item name="permissions" label="Permissions" rules={[{ required: true }]}><Select mode="multiple" aria-label="permissions" options={PERMS.map((p) => ({ value: p, label: p }))} /></Form.Item>
        </Form>
      </Modal>
      <Secret title="Your new API key" value={secret} note="This is the only time the full key is shown. Store it somewhere safe." onClose={() => setSecret(null)} />
    </Card>
  );
}

function Deliveries({ hook, onClose }: { hook: any; onClose: () => void }) {
  const { message } = App.useApp();
  const { data, refetch } = useQuery({ queryKey: ['deliveries', hook.id], queryFn: () => api<any[]>(`/integration/webhooks/${hook.id}/deliveries`), refetchInterval: 5000 });
  return (
    <Modal open title={`Deliveries: ${hook.name}`} footer={null} onCancel={onClose} width={760}>
      <Table size="small" rowKey="id" dataSource={data ?? []} pagination={false} columns={[
        { title: 'Event', dataIndex: 'eventType' }, { title: 'Status', dataIndex: 'status', render: tag }, { title: 'Tries', dataIndex: 'attempts' }, { title: 'HTTP', dataIndex: 'responseStatus' },
        { title: 'Error', dataIndex: 'error' }, { title: 'Created', dataIndex: 'createdAt', render: dt },
        { title: '', render: (_, r: any) => ['FAILED', 'DELIVERED'].includes(r.status) && <Button size="small" onClick={async () => { try { await api(`/integration/deliveries/${r.id}/redeliver`, { body: {} }); refetch(); } catch (e) { message.error((e as Error).message); } }}>Send again</Button> }]} />
    </Modal>
  );
}

function Webhooks() {
  const { message } = App.useApp();
  const qc = useQueryClient();
  const { data } = useQuery({ queryKey: ['webhooks'], queryFn: () => api<any[]>('/integration/webhooks') });
  const [open, setOpen] = useState(false), [secret, setSecret] = useState<string | null>(null), [show, setShow] = useState<any>(null);
  const [form] = Form.useForm();
  const create = useMutation({
    mutationFn: (v: any) => api('/integration/webhooks', { body: { ...v, events: (v.events ?? '').split(',').map((s: string) => s.trim()).filter(Boolean) } }),
    onSuccess: (r: any) => { setOpen(false); form.resetFields(); setSecret(r.secret); qc.invalidateQueries({ queryKey: ['webhooks'] }); }, onError: (e: Error) => message.error(e.message),
  });
  const act = async (fn: () => Promise<unknown>, ok: string) => { try { await fn(); message.success(ok); qc.invalidateQueries({ queryKey: ['webhooks'] }); } catch (e) { message.error((e as Error).message); } };
  return (
    <Card extra={<Button type="primary" onClick={() => setOpen(true)}>New webhook</Button>}>
      <p>Each event is POSTed as JSON with an <code>X-CRM-Signature: t=…,v1=…</code> header (HMAC-SHA256 of <code>t.body</code> with the webhook secret). Failed deliveries are retried with back-off and the webhook switches off after 25 failures in a row.</p>
      <Table size="small" rowKey="id" dataSource={data ?? []} pagination={false} columns={[
        { title: 'Name', dataIndex: 'name' }, { title: 'URL', dataIndex: 'url', ellipsis: true }, { title: 'Events', dataIndex: 'events', render: (v: string[]) => v.map((e) => <Tag key={e}>{e}</Tag>) },
        { title: 'Status', render: (_, r: any) => (r.active ? tag('ACTIVE') : <span title={r.disabledReason}>{tag('OFF')}</span>) }, { title: 'Failures', dataIndex: 'consecutiveFailures' },
        { title: '', render: (_, r: any) => (
          <Space size={4}>
            <Button size="small" onClick={() => setShow(r)}>Deliveries</Button>
            <Button size="small" onClick={() => act(() => api(`/integration/webhooks/${r.id}/ping`, { body: {} }), 'Test event queued')}>Test</Button>
            <Button size="small" onClick={() => act(() => api(`/integration/webhooks/${r.id}`, { method: 'PATCH', body: { active: !r.active } }), r.active ? 'Switched off' : 'Switched on')}>{r.active ? 'Switch off' : 'Switch on'}</Button>
            <Button size="small" danger onClick={() => act(() => api(`/integration/webhooks/${r.id}`, { method: 'DELETE' }), 'Deleted')}>Delete</Button>
          </Space>) }]} />
      <Modal open={open} title="New webhook" onCancel={() => setOpen(false)} onOk={() => form.submit()} okText="Create" confirmLoading={create.isPending} forceRender>
        <Form form={form} layout="vertical" onFinish={(v) => create.mutate(v)}>
          <Form.Item name="name" label="Name" rules={[{ required: true }]}><Input aria-label="name" /></Form.Item>
          <Form.Item name="url" label="Endpoint URL (https)" rules={[{ required: true }]}><Input aria-label="url" placeholder="https://example.com/crm-hook" /></Form.Item>
          <Form.Item name="events" label="Events, comma separated" extra="Examples: lead.created, ticket.*, * (everything). Empty means everything."><Input aria-label="events" /></Form.Item>
        </Form>
      </Modal>
      <Secret title="Signing secret" value={secret} note="Use this secret to verify the signature. It is shown only now." onClose={() => setSecret(null)} />
      {show && <Deliveries hook={show} onClose={() => setShow(null)} />}
    </Card>
  );
}

function PortalUsers() {
  const { message } = App.useApp();
  const qc = useQueryClient();
  const { data } = useQuery({ queryKey: ['portal-users'], queryFn: () => api<any[]>('/portal-users') });
  const [open, setOpen] = useState(false), [contact, setContact] = useState<string | undefined>(), [token, setToken] = useState<string | null>(null);
  return (
    <Card extra={<Button type="primary" onClick={() => setOpen(true)}>Invite a customer</Button>}>
      <p>Customers sign in at <code>{location.origin}/login</code> (accept invitation tab) and then see only their own company's tickets, quotations, contracts and orders.</p>
      <Table size="small" rowKey="id" dataSource={data ?? []} pagination={false} columns={[
        { title: 'Name', dataIndex: 'fullName' }, { title: 'E-mail', dataIndex: 'email' }, { title: 'Company', dataIndex: 'accountName' }, { title: 'Status', dataIndex: 'status', render: tag },
        { title: '', render: (_, r: any) => r.status !== 'DEACTIVATED' && <Button size="small" danger onClick={async () => { try { await api(`/portal-users/${r.id}/deactivate`, { body: {} }); qc.invalidateQueries({ queryKey: ['portal-users'] }); } catch (e) { message.error((e as Error).message); } }}>Deactivate</Button> }]} />
      <Modal open={open} title="Invite a customer contact" onCancel={() => setOpen(false)} okText="Invite" okButtonProps={{ disabled: !contact }}
        onOk={async () => { try { const r = await api('/portal-users/invite', { body: { contactId: contact } }); setOpen(false); setContact(undefined); setToken(r.inviteToken); qc.invalidateQueries({ queryKey: ['portal-users'] }); } catch (e) { message.error((e as Error).message); } }}>
        <p>The contact needs an e-mail address and an account.</p>
        <RefSelect resource="contacts" value={contact} onChange={setContact} label={(r: any) => `${r.firstName ?? ''} ${r.lastName} ${r.email ? `(${r.email})` : ''}`} placeholder="Find a contact" />
      </Modal>
      <Secret title="Invitation code" value={token} note="Send this code to the customer. It is shown only now and expires in a few days." onClose={() => setToken(null)} />
    </Card>
  );
}

export default function Integrations() {
  return (
    <>
      <div className="page-head"><h2>Integrations</h2></div>
      <Tabs items={[{ key: 'k', label: 'API keys', children: <ApiKeys /> }, { key: 'w', label: 'Webhooks', children: <Webhooks /> }, { key: 'p', label: 'Customer portal users', children: <PortalUsers /> }]} />
    </>
  );
}
