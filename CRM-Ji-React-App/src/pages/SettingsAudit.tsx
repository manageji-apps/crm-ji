import { useEffect, useState } from 'react';
import { App, Button, Card, Descriptions, Form, Input, InputNumber, Select, Space, Table, Tabs, Tag } from 'antd';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, ApiError, Page, qs, useAuth } from '../api';
import ApprovalRules from './ApprovalRules';
import SupportSettings from './SupportSettings';
import ResourcePage from '../components/ResourcePage';
import { dt, tag } from '../format';

function Organization() {
  const { message } = App.useApp();
  const can = useAuth((s) => s.can);
  const qc = useQueryClient();
  const org = useQuery({ queryKey: ['org'], queryFn: () => api('/organizations/current') });
  const settings = useQuery({ queryKey: ['settings'], queryFn: () => api<Record<string, any>>('/settings') });
  const [form] = Form.useForm(), [rules] = Form.useForm();
  useEffect(() => { if (org.data) form.setFieldsValue({ ...org.data, currency: org.data.tenant.currency, timezone: org.data.tenant.timezone }); }, [org.data]);
  useEffect(() => { if (settings.data) rules.setFieldsValue(settings.data); }, [settings.data]);
  const admin = can('tenant.admin');
  return (
    <Space direction="vertical" style={{ width: '100%' }} size="large">
      <Card title="Organization">
        <Form form={form} layout="vertical" disabled={!admin} onFinish={async (v) => {
          try { await api('/organizations/current', { method: 'PATCH', body: { name: v.name, legalName: v.legalName, taxId: v.taxId, phone: v.phone, email: v.email, website: v.website, city: v.city, country: v.country, currency: v.currency, timezone: v.timezone } }); message.success('Saved'); void qc.invalidateQueries({ queryKey: ['org'] }); void qc.invalidateQueries({ queryKey: ['me'] }); }
          catch (e) { message.error((e as ApiError).message); }
        }}>
          <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr 1fr', gap: '0 16px' }}>
            <Form.Item name="name" label="Name" rules={[{ required: true }]}><Input /></Form.Item>
            <Form.Item name="legalName" label="Legal name"><Input /></Form.Item>
            <Form.Item name="taxId" label="Tax ID"><Input /></Form.Item>
            <Form.Item name="phone" label="Phone"><Input /></Form.Item>
            <Form.Item name="email" label="E-mail"><Input /></Form.Item>
            <Form.Item name="website" label="Website"><Input /></Form.Item>
            <Form.Item name="city" label="City"><Input /></Form.Item>
            <Form.Item name="country" label="Country"><Input /></Form.Item>
            <Form.Item name="currency" label="Currency"><Select options={['INR', 'USD', 'EUR', 'GBP', 'AED', 'SGD', 'AUD'].map((v) => ({ value: v }))} /></Form.Item>
            <Form.Item name="timezone" label="Time zone"><Input /></Form.Item>
          </div>
          {admin && <Button type="primary" htmlType="submit">Save organization</Button>}
        </Form>
      </Card>
      <Card title="Business rules" extra="Tenant-configurable: nothing here is hard-coded">
        <Form form={rules} layout="vertical" disabled={!admin} onFinish={async (v) => {
          try { await api('/settings', { method: 'PUT', body: { 'lead.assignment.mode': v['lead.assignment.mode'], 'lead.followup.hours': v['lead.followup.hours'], 'lead.response.hours': v['lead.response.hours'], 'alert.inactive.days': v['alert.inactive.days'] } }); message.success('Rules saved'); void qc.invalidateQueries({ queryKey: ['settings'] }); }
          catch (e) { message.error((e as ApiError).message); }
        }}>
          <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '0 16px' }}>
            <Form.Item name="lead.assignment.mode" label="New lead assignment"><Select options={[{ value: 'ROUND_ROBIN', label: 'Round-robin across sales users' }, { value: 'MANUAL', label: 'Manual (stay unassigned)' }]} /></Form.Item>
            <Form.Item name="lead.followup.hours" label="First follow-up task due after (hours)"><InputNumber min={1} max={8760} style={{ width: '100%' }} /></Form.Item>
            <Form.Item name="lead.response.hours" label="Lead response target (hours)"><InputNumber min={1} max={8760} style={{ width: '100%' }} /></Form.Item>
            <Form.Item name="alert.inactive.days" label="Customer inactivity alert (days)"><InputNumber min={1} max={8760} style={{ width: '100%' }} /></Form.Item>
          </div>
          {admin && <Button type="primary" htmlType="submit">Save rules</Button>}
        </Form>
      </Card>
    </Space>
  );
}

function Pipelines() {
  const { data } = useQuery({ queryKey: ['pipelines'], queryFn: () => api<any[]>('/pipelines') });
  return (
    <Space direction="vertical" style={{ width: '100%' }}>
      {(data ?? []).map((p) => (
        <Card key={p.id} title={<span>{p.name} {p.isDefault && <Tag color="blue">Default</Tag>}</span>} size="small">
          <Table size="small" rowKey="id" pagination={false} dataSource={p.stages}
            columns={[{ title: '#', dataIndex: 'position', width: 50 }, { title: 'Stage', dataIndex: 'name' }, { title: 'Probability', dataIndex: 'probability', render: (v) => `${v}%` },
              { title: 'Type', dataIndex: 'stageType', render: tag }, { title: 'Required to enter', dataIndex: 'requiredFields', render: (v: string[]) => v.map((x) => <Tag key={x}>{x}</Tag>) }]} />
        </Card>))}
    </Space>
  );
}

export default function Settings() {
  const can = useAuth((s) => s.can);
  return (
    <>
      <div className="page-head"><h2>Settings</h2></div>
      <Tabs items={[
        { key: 'o', label: 'Organization & rules', children: <Organization /> },
        { key: 'p', label: 'Pipelines', children: <Pipelines /> },
        { key: 'q', label: 'Quotation approvals', children: <ApprovalRules /> },
        { key: 'h', label: 'Helpdesk', children: <SupportSettings /> },
        { key: 'b', label: 'Branches', children: <ResourcePage resource="branches" title="Branches" perm="tenant" defaultSort="name" noEdit={!can('tenant.admin')} noCreate={!can('tenant.admin')}
            fields={[{ name: 'name', label: 'Name', type: 'text', required: true }, { name: 'code', label: 'Code', type: 'text' }, { name: 'city', label: 'City', type: 'text' }, { name: 'state', label: 'State', type: 'text' }, { name: 'country', label: 'Country', type: 'text' }, { name: 'phone', label: 'Phone', type: 'text' }, { name: 'active', label: 'Active', type: 'switch' }]}
            columns={[{ key: 'name', title: 'Name' }, { key: 'code', title: 'Code' }, { key: 'city', title: 'City' }, { key: 'active', title: 'Active', render: (v) => (v ? 'Yes' : 'No') }]} /> },
        { key: 'd', label: 'Departments', children: <ResourcePage resource="departments" title="Departments" perm="tenant" defaultSort="name" noEdit={!can('tenant.admin')} noCreate={!can('tenant.admin')}
            fields={[{ name: 'name', label: 'Name', type: 'text', required: true }, { name: 'code', label: 'Code', type: 'text' }, { name: 'active', label: 'Active', type: 'switch' }]}
            columns={[{ key: 'name', title: 'Name' }, { key: 'code', title: 'Code' }, { key: 'active', title: 'Active', render: (v) => (v ? 'Yes' : 'No') }]} /> },
        { key: 's', label: 'Lead sources', children: <ResourcePage resource="lead-sources" title="Lead sources" perm="tenant" defaultSort="name" noEdit={!can('tenant.admin')} noCreate={!can('tenant.admin')}
            fields={[{ name: 'name', label: 'Name', type: 'text', required: true }, { name: 'active', label: 'Active', type: 'switch' }]}
            columns={[{ key: 'name', title: 'Name' }, { key: 'active', title: 'Active', render: (v) => (v ? 'Yes' : 'No') }]} /> },
      ]} />
    </>
  );
}

export function Audit() {
  const [page, setPage] = useState(0), [f, setF] = useState<Record<string, string | undefined>>({});
  const { data, isFetching } = useQuery({ queryKey: ['audit', page, f], queryFn: () => api<Page>(`/audit-logs${qs({ page, size: 25, ...f })}`) });
  return (
    <>
      <div className="page-head">
        <h2>Audit trail</h2>
        <Space wrap>
          <Select allowClear placeholder="Entity" style={{ width: 150 }} onChange={(v) => { setF((s) => ({ ...s, entityType: v })); setPage(0); }}
            options={['lead', 'account', 'contact', 'opportunity', 'activity', 'user', 'role', 'document', 'pipeline', 'settings'].map((v) => ({ value: v }))} />
          <Select allowClear placeholder="Outcome" style={{ width: 130 }} onChange={(v) => { setF((s) => ({ ...s, outcome: v })); setPage(0); }} options={[{ value: 'SUCCESS' }, { value: 'DENIED' }]} />
          <Input.Search allowClear placeholder="Action, e.g. lead.*" style={{ width: 200 }} onSearch={(v) => { setF((s) => ({ ...s, action: v || undefined })); setPage(0); }} />
        </Space>
      </div>
      <Table rowKey="id" size="small" loading={isFetching} dataSource={data?.items} pagination={{ current: page + 1, pageSize: 25, total: data?.total, onChange: (p) => setPage(p - 1) }}
        expandable={{ rowExpandable: (r: any) => !!(r.before || r.after || r.details), expandedRowRender: (r: any) => <pre style={{ margin: 0, fontSize: 12 }}>{JSON.stringify({ before: r.before, after: r.after, details: r.details }, null, 2)}</pre> }}
        columns={[{ title: 'When', dataIndex: 'occurredAt', render: dt, width: 160 }, { title: 'Who', dataIndex: 'actorLabel' }, { title: 'Action', dataIndex: 'action' },
          { title: 'Entity', dataIndex: 'entityType' }, { title: 'Outcome', dataIndex: 'outcome', render: tag }, { title: 'Correlation', dataIndex: 'correlationId', ellipsis: true, width: 120 }]} />
    </>
  );
}
export { Descriptions };
