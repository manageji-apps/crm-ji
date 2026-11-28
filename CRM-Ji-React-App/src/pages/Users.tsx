import { useState } from 'react';
import { Alert, App, Button, Form, Input, Modal, Popconfirm, Select, Space, Table, Tabs, Tag, Checkbox } from 'antd';
import { PlusOutlined } from '@ant-design/icons';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, ApiError, Page, useAuth } from '../api';
import { tag } from '../format';

function UsersTab() {
  const { message } = App.useApp();
  const qc = useQueryClient();
  const me = useAuth((s) => s.me);
  const can = useAuth((s) => s.can);
  const users = useQuery({ queryKey: ['users'], queryFn: () => api<Page>('/users?size=200') });
  const roles = useQuery({ queryKey: ['roles'], queryFn: () => api<any[]>('/roles') });
  const [invite, setInvite] = useState(false), [token, setToken] = useState<string | null>(null), [editRoles, setEditRoles] = useState<any>(null);
  const [form] = Form.useForm(), [rform] = Form.useForm();
  const reload = () => { void qc.invalidateQueries({ queryKey: ['users'] }); void qc.invalidateQueries({ queryKey: ['users-lite'] }); };
  const call = async (fn: () => Promise<unknown>, ok: string) => { try { await fn(); message.success(ok); reload(); } catch (e) { message.error((e as ApiError).message); } };
  const roleOptions = (roles.data ?? []).map((r) => ({ value: r.code, label: r.name }));

  return (
    <>
      <div className="page-head"><span /> {can('user.write') && <Button type="primary" icon={<PlusOutlined />} onClick={() => { form.resetFields(); setInvite(true); }}>Invite user</Button>}</div>
      <Table rowKey="id" loading={users.isFetching} dataSource={users.data?.items} pagination={false}
        columns={[
          { title: 'Name', dataIndex: 'fullName' }, { title: 'E-mail', dataIndex: 'email' }, { title: 'Status', dataIndex: 'status', render: tag },
          { title: 'Roles', dataIndex: 'roleCodes', render: (v: string[]) => v.map((r) => <Tag key={r}>{r}</Tag>) },
          { title: '', render: (_, u: any) => can('user.write') && (
            <Space>
              <Button size="small" onClick={() => { rform.setFieldsValue({ roleCodes: u.roleCodes }); setEditRoles(u); }}>Roles</Button>
              {u.status === 'INVITED' && <Button size="small" onClick={() => call(async () => setToken((await api<any>(`/users/${u.id}/reinvite`, { body: {} })).inviteToken), 'New invitation created')}>Re-invite</Button>}
              {u.status === 'DEACTIVATED'
                ? <Button size="small" onClick={() => call(() => api(`/users/${u.id}/activate`, { body: {} }), 'User activated')}>Activate</Button>
                : u.id !== me?.userId && <Popconfirm title="Deactivate this user? They are signed out immediately." onConfirm={() => call(() => api(`/users/${u.id}/deactivate`, { body: {} }), 'User deactivated')}><Button size="small" danger>Deactivate</Button></Popconfirm>}
            </Space>) },
        ]} />
      <Modal forceRender open={invite} title="Invite user" onCancel={() => setInvite(false)} onOk={() => form.submit()}>
        <Form form={form} layout="vertical" onFinish={async (v) => {
          try { const r = await api<any>('/users/invite', { body: v }); setInvite(false); setToken(r.inviteToken); reload(); }
          catch (e) { const err = e as ApiError; form.setFields((err.details ?? []).map((x) => ({ name: x.field, errors: [x.message] }))); message.error(err.message); }
        }}>
          <Form.Item name="fullName" label="Full name" rules={[{ required: true }]}><Input /></Form.Item>
          <Form.Item name="email" label="E-mail" rules={[{ required: true, type: 'email' }]}><Input /></Form.Item>
          <Form.Item name="roleCodes" label="Roles" rules={[{ required: true }]}><Select mode="multiple" options={roleOptions} /></Form.Item>
        </Form>
      </Modal>
      <Modal open={!!token} title="Invitation created" footer={<Button type="primary" onClick={() => setToken(null)}>Done</Button>} onCancel={() => setToken(null)}>
        <Alert type="info" showIcon message="E-mail delivery arrives with the notification module. Share this one-time code with the user; it is shown only now." />
        <Input.TextArea readOnly rows={2} style={{ marginTop: 12, fontFamily: 'monospace' }} value={token ?? ''} onFocus={(e) => e.target.select()} />
        <p style={{ marginTop: 8 }}>The user opens the sign-in page, chooses <b>Accept invitation</b> and sets a password.</p>
      </Modal>
      <Modal forceRender open={!!editRoles} title={`Roles for ${editRoles?.fullName}`} onCancel={() => setEditRoles(null)} onOk={() => rform.submit()}>
        <Form form={rform} layout="vertical" onFinish={(v) => call(async () => { await api(`/users/${editRoles.id}/roles`, { method: 'PUT', body: v }); setEditRoles(null); }, 'Roles updated')}>
          <Form.Item name="roleCodes" label="Roles" rules={[{ required: true }]}><Select mode="multiple" options={roleOptions} /></Form.Item>
        </Form>
      </Modal>
    </>
  );
}

function RolesTab() {
  const { message } = App.useApp();
  const qc = useQueryClient();
  const can = useAuth((s) => s.can);
  const roles = useQuery({ queryKey: ['roles'], queryFn: () => api<any[]>('/roles') });
  const perms = useQuery({ queryKey: ['permissions'], queryFn: () => api<any[]>('/permissions') });
  const [edit, setEdit] = useState<any>(null), [create, setCreate] = useState(false);
  const [form] = Form.useForm();
  const groups = Object.entries((perms.data ?? []).reduce((a: Record<string, any[]>, p) => ((a[p.module] ??= []).push(p), a), {}));
  const save = async (v: any) => {
    try {
      if (create) await api('/roles', { body: v }); else await api(`/roles/${edit.id}/permissions`, { method: 'PUT', body: { permissions: v.permissions } });
      message.success('Saved'); setEdit(null); setCreate(false); void qc.invalidateQueries({ queryKey: ['roles'] });
    } catch (e) { message.error((e as ApiError).message); }
  };
  return (
    <>
      <div className="page-head"><span />{can('tenant.admin') && <Button icon={<PlusOutlined />} onClick={() => { form.resetFields(); setCreate(true); }}>New role</Button>}</div>
      <Table rowKey="id" dataSource={roles.data} pagination={false}
        columns={[{ title: 'Role', dataIndex: 'name', render: (v, r: any) => <span><b>{v}</b> <Tag>{r.code}</Tag></span> }, { title: 'Description', dataIndex: 'description' }, { title: 'Users', dataIndex: 'userCount', width: 80 },
          { title: 'Permissions', dataIndex: 'permissions', render: (p: string[]) => `${p.length}` },
          { title: '', render: (_, r: any) => can('tenant.admin') && r.code !== 'ADMIN' && <Button size="small" onClick={() => { form.setFieldsValue({ permissions: r.permissions }); setEdit(r); }}>Edit permissions</Button> }]} />
      <Modal forceRender open={!!edit || create} width={720} title={create ? 'New role' : `Permissions of ${edit?.name}`} onCancel={() => { setEdit(null); setCreate(false); }} onOk={() => form.submit()}>
        <Form form={form} layout="vertical" onFinish={save}>
          {create && <><Form.Item name="code" label="Code" rules={[{ required: true, pattern: /^[A-Z][A-Z0-9_]{2,39}$/, message: '3-40 capitals, digits or _' }]}><Input /></Form.Item><Form.Item name="name" label="Name" rules={[{ required: true }]}><Input /></Form.Item></>}
          <Form.Item name="permissions" label="Permissions">
            <Checkbox.Group style={{ width: '100%' }}>
              {groups.map(([m, list]) => <div key={m} style={{ marginBottom: 8 }}><b style={{ textTransform: 'capitalize' }}>{m}</b><br />{list.map((p: any) => <Checkbox key={p.code} value={p.code} style={{ width: 300 }}>{p.description}</Checkbox>)}</div>)}
            </Checkbox.Group>
          </Form.Item>
        </Form>
      </Modal>
    </>
  );
}

export default function Users() {
  return <><div className="page-head"><h2>Users & roles</h2></div><Tabs items={[{ key: 'u', label: 'Users', children: <UsersTab /> }, { key: 'r', label: 'Roles & permissions', children: <RolesTab /> }]} /></>;
}
