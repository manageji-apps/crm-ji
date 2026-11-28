import { useEffect } from 'react';
import { App, Button, Card, Checkbox, Form, Input, Radio, Space, Typography } from 'antd';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, ApiError, useAuth } from '../api';
import ResourcePage from '../components/ResourcePage';
import { opts, tag } from '../format';

const DAYS = [{ value: '1', label: 'Mon' }, { value: '2', label: 'Tue' }, { value: '3', label: 'Wed' }, { value: '4', label: 'Thu' }, { value: '5', label: 'Fri' }, { value: '6', label: 'Sat' }, { value: '7', label: 'Sun' }];

function Hours() {
  const { message } = App.useApp();
  const qc = useQueryClient();
  const admin = useAuth((s) => s.can)('tenant.admin');
  const [form] = Form.useForm();
  const s = useQuery({ queryKey: ['settings'], queryFn: () => api<Record<string, any>>('/settings') });
  useEffect(() => {
    if (!s.data) return;
    form.setFieldsValue({
      start: s.data['support.hours.start'], end: s.data['support.hours.end'], days: String(s.data['support.hours.days'] ?? '').split(',').filter(Boolean),
      pause: String(s.data['support.sla.pause_statuses'] ?? '').split(',').filter(Boolean), mode: s.data['support.assignment.mode'],
    });
  }, [s.data, form]);
  const save = async (v: any) => {
    try {
      await api('/settings', { method: 'PUT', body: {
        'support.hours.start': v.start, 'support.hours.end': v.end, 'support.hours.days': [...v.days].sort().join(','),
        'support.sla.pause_statuses': (v.pause ?? []).join(','), 'support.assignment.mode': v.mode } });
      message.success('Support settings saved'); void qc.invalidateQueries({ queryKey: ['settings'] });
    } catch (e) { const err = e as ApiError; message.error(err.details?.length ? err.details.map((x) => `${x.message}`).join('; ') : err.message, 6); }
  };
  return (
    <Card title="Support hours and rules" style={{ marginBottom: 16 }}>
      <Typography.Paragraph type="secondary">Service-level targets that count business hours only use these hours (in the organization's time zone). Urgent tickets are counted around the clock by default.</Typography.Paragraph>
      <Form name="support_hours" form={form} layout="vertical" onFinish={save} disabled={!admin}>
        <Space wrap align="start">
          <Form.Item name="start" label="Opens" rules={[{ required: true, pattern: /^\d{2}:\d{2}$/, message: 'Use HH:MM, e.g. 09:00' }]}><Input style={{ width: 100 }} /></Form.Item>
          <Form.Item name="end" label="Closes" rules={[{ required: true, pattern: /^\d{2}:\d{2}$/, message: 'Use HH:MM, e.g. 18:00' }]}><Input style={{ width: 100 }} /></Form.Item>
          <Form.Item name="days" label="Working days" rules={[{ required: true, type: 'array', min: 1, message: 'Pick at least one day' }]}><Checkbox.Group options={DAYS} /></Form.Item>
        </Space>
        <Form.Item name="pause" label="The service clock pauses while a ticket is"><Checkbox.Group options={[{ value: 'PENDING_CUSTOMER', label: 'Waiting for customer' }, { value: 'ON_HOLD', label: 'On hold' }]} /></Form.Item>
        <Form.Item name="mode" label="New tickets are"><Radio.Group options={[{ value: 'AUTO', label: 'Assigned automatically to the least busy agent' }, { value: 'MANUAL', label: 'Left for agents to take or a manager to assign' }]} /></Form.Item>
        {admin && <Button type="primary" htmlType="submit">Save</Button>}
      </Form>
    </Card>
  );
}

const active = { name: 'active', label: 'Active', type: 'switch' as const };
const yes = (v: any) => (v ? 'Yes' : 'No');

/** Settings tab: categories, queues, SLA policies and support hours. */
export default function SupportSettings() {
  return (
    <>
      <Hours />
      <ResourcePage resource="sla-policies" title="Service-level policies" perm="ticket" writePerm="support.configure" deletePerm="support.configure" noDelete
        fields={[{ name: 'name', label: 'Name', type: 'text', required: true }, { name: 'priority', label: 'Priority', type: 'select', required: true, createOnly: true, options: opts('LOW', 'NORMAL', 'HIGH', 'URGENT') },
          { name: 'responseMinutes', label: 'First response within (minutes)', type: 'number', required: true }, { name: 'resolutionMinutes', label: 'Resolution within (minutes)', type: 'number', required: true },
          { name: 'warnPct', label: 'Warn at (% of the time)', type: 'number' }, { name: 'businessHoursOnly', label: 'Count business hours only', type: 'switch' }, active]}
        columns={[{ key: 'name', title: 'Name' }, { key: 'priority', title: 'Priority', render: tag }, { key: 'responseMinutes', title: 'Response (min)' }, { key: 'resolutionMinutes', title: 'Resolution (min)' },
          { key: 'warnPct', title: 'Warn at', render: (v) => `${v}%` }, { key: 'businessHoursOnly', title: 'Business hours', render: yes }, { key: 'active', title: 'Active', render: yes }]} />
      <div style={{ height: 16 }} />
      <ResourcePage resource="ticket-queues" title="Queues" perm="ticket" writePerm="support.configure" deletePerm="support.configure" defaultSort="name"
        fields={[{ name: 'name', label: 'Name', type: 'text', required: true }, active]} columns={[{ key: 'name', title: 'Name' }, { key: 'active', title: 'Active', render: yes }]} />
      <div style={{ height: 16 }} />
      <ResourcePage resource="ticket-categories" title="Ticket categories" perm="ticket" writePerm="support.configure" deletePerm="support.configure" defaultSort="name"
        fields={[{ name: 'name', label: 'Name', type: 'text', required: true }, active]} columns={[{ key: 'name', title: 'Name' }, { key: 'active', title: 'Active', render: yes }]} />
    </>
  );
}
