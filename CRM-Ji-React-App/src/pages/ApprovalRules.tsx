import { useState } from 'react';
import { App, Button, Card, Form, Input, InputNumber, Modal, Popconfirm, Select, Space, Switch, Table, Tag, Typography } from 'antd';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, ApiError, useAuth } from '../api';
import { money, roleLabel } from '../format';


/** Settings tab: who must approve which quotations. */
export default function ApprovalRules() {
  const { message } = App.useApp();
  const qc = useQueryClient();
  const can = useAuth((s) => s.can);
  const admin = can('approval.configure');
  const rules = useQuery({ queryKey: ['approval-rules'], queryFn: () => api<any[]>('/approval-rules') });
  const roles = useQuery({ queryKey: ['roles'], enabled: can('user.read'), queryFn: () => api<any[]>('/roles') });
  const settings = useQuery({ queryKey: ['settings'], queryFn: () => api<Record<string, any>>('/settings') });
  const [edit, setEdit] = useState<any>(null);
  const [form] = Form.useForm();
  const reload = () => qc.invalidateQueries({ queryKey: ['approval-rules'] });
  const roleOptions = (roles.data ?? []).map((r: any) => ({ value: r.code, label: r.name }));

  const open = (r: any | null) => {
    setEdit(r ?? {});
    form.resetFields();
    form.setFieldsValue(r
      ? { ...r, minTotal: r.minTotal != null ? Number(r.minTotal) : undefined, minDiscountPct: r.minDiscountPct != null ? Number(r.minDiscountPct) : undefined, currency: r.currency?.trim() }
      : { active: true, priority: 100, steps: [] });
  };
  const save = async (v: any) => {
    const body = { ...v, minTotal: v.minTotal ?? null, minDiscountPct: v.minDiscountPct ?? null, currency: v.currency || null, ...(edit.id ? { version: edit.version } : {}) };
    try { await api(edit.id ? `/approval-rules/${edit.id}` : '/approval-rules', { method: edit.id ? 'PUT' : 'POST', body }); message.success('Saved'); setEdit(null); void reload(); }
    catch (e) { const err = e as ApiError; message.error(err.details?.length ? err.details.map((x) => `${x.field}: ${x.message}`).join('; ') : err.message, 6); }
  };
  const del = async (id: string) => { await api(`/approval-rules/${id}`, { method: 'DELETE' }); void reload(); };
  const self = settings.data?.['quote.approval.self_approval'] === true;
  const setSelf = async (v: boolean) => {
    try { await api('/settings', { method: 'PUT', body: { 'quote.approval.self_approval': v } }); void qc.invalidateQueries({ queryKey: ['settings'] }); }
    catch (e) { message.error((e as ApiError).message); }
  };

  return (
    <Card title="Quotation approval rules" extra={admin && <Button type="primary" onClick={() => open(null)}>Add rule</Button>}>
      <Typography.Paragraph type="secondary">
        A rule applies when <b>all</b> of its conditions are met. If several rules apply, their approver roles are asked in rule-priority order and each role only once. If none applies, the quotation is approved automatically.
      </Typography.Paragraph>
      <Space style={{ marginBottom: 12 }}>
        <Switch checked={self} disabled={!admin} onChange={setSelf} aria-label="Allow self approval" />
        <span>Allow the person who submitted a quotation to approve it (for very small teams)</span>
      </Space>
      <Table rowKey="id" size="small" pagination={false} loading={rules.isFetching} dataSource={rules.data}
        columns={[
          { title: 'Priority', dataIndex: 'priority', width: 80 },
          { title: 'Rule', dataIndex: 'name', render: (v, r: any) => <>{v}{!r.active && <Tag style={{ marginLeft: 8 }}>inactive</Tag>}</> },
          { title: 'When', render: (_, r: any) => [r.minTotal != null && `total ≥ ${money(r.minTotal, r.currency?.trim() || 'INR')}`, r.minDiscountPct != null && `a line discount ≥ ${Number(r.minDiscountPct)}%`, r.currency && `currency ${r.currency.trim()}`].filter(Boolean).join(' and ') || 'always' },
          { title: 'Approvers (in order)', render: (_, r: any) => r.steps.map((s: string, i: number) => <Tag key={s} color="blue">{i + 1}. {roleLabel(s)}</Tag>) },
          ...(admin ? [{ title: '', render: (_: any, r: any) => (
            <Space><Button size="small" onClick={() => open(r)}>Edit</Button><Popconfirm title="Delete this rule?" onConfirm={() => del(r.id)}><Button size="small" danger>Delete</Button></Popconfirm></Space>) }] : []),
        ]} />
      <Modal forceRender destroyOnHidden open={!!edit} title={edit?.id ? 'Edit rule' : 'Add rule'} onCancel={() => setEdit(null)} onOk={() => form.submit()} okText="Save">
        <Form name="approvalRule" form={form} layout="vertical" onFinish={save}>
          <Form.Item name="name" label="Name" rules={[{ required: true }]}><Input maxLength={120} /></Form.Item>
          <Form.Item name="description" label="Description"><Input maxLength={500} /></Form.Item>
          <Space align="start" wrap>
            <Form.Item name="minTotal" label="Total at least"><InputNumber min={0} style={{ width: 150 }} /></Form.Item>
            <Form.Item name="minDiscountPct" label="Line discount at least"><InputNumber min={0} max={100} suffix="%" style={{ width: 150 }} /></Form.Item>
            <Form.Item name="currency" label="Currency (optional)"><Input maxLength={3} style={{ width: 100 }} /></Form.Item>
            <Form.Item name="priority" label="Priority"><InputNumber min={1} max={1000} /></Form.Item>
          </Space>
          <Form.Item name="steps" label="Approver roles, in order" rules={[{ required: true, type: 'array', min: 1, message: 'Choose at least one role' }]}>
            <Select mode="multiple" options={roleOptions} placeholder="Select roles in the order they should approve" />
          </Form.Item>
          <Form.Item name="active" label="Active" valuePropName="checked"><Switch /></Form.Item>
        </Form>
      </Modal>
    </Card>
  );
}
