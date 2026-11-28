import { useState } from 'react';
import { App, Alert, Button, Descriptions, Drawer, Form, Input, InputNumber, Modal, Select, Space, Switch, Tabs, Timeline } from 'antd';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, ApiError, useAuth } from '../api';
import ResourcePage, { FieldDef, RefSelect, useUsers } from '../components/ResourcePage';
import { d, dt, money, opts, tag } from '../format';
import AiAssist, { ScoreFactors } from '../components/AiAssist';

const sources = (list: any[]) => list.map((s) => ({ value: s.id, label: s.name }));

function LeadDrawer({ id, onClose }: { id: string; onClose: () => void }) {
  const { message } = App.useApp();
  const qc = useQueryClient();
  const can = useAuth((s) => s.can);
  const users = useUsers().data?.items ?? [];
  const { data: lead, refetch } = useQuery({ queryKey: ['lead', id], queryFn: () => api(`/leads/${id}`) });
  const { data: hist } = useQuery({ queryKey: ['lead-history', id], queryFn: () => api(`/leads/${id}/history`) });
  const { data: dups } = useQuery({ queryKey: ['lead-dups', id], queryFn: () => api<any[]>(`/leads/${id}/duplicates`) });
  const [modal, setModal] = useState<'disqualify' | 'assign' | 'convert' | null>(null);
  const [fDis] = Form.useForm(), [fAssign] = Form.useForm(), [fConv] = Form.useForm();
  const refresh = () => { void refetch(); void qc.invalidateQueries({ queryKey: ['lead-history', id] }); void qc.invalidateQueries({ queryKey: ['leads'] }); };
  const act = async (path: string, body?: unknown, ok = 'Done') => {
    try { await api(`/leads/${id}/${path}`, { body: body ?? {} }); message.success(ok); setModal(null); refresh(); return true; }
    catch (e) { message.error((e as ApiError).message); return false; }
  };
  if (!lead) return <Drawer open width={560} onClose={onClose} loading />;
  const st = lead.status as string;
  const write = can('lead.write');

  return (
    <Drawer open width={600} onClose={onClose} title={<Space>{lead.name} {tag(st)} {tag(lead.rating)}</Space>}
      extra={write && (
        <Space wrap>
          {st === 'NEW' && <Button onClick={() => act('contacted', {}, 'Marked as contacted')}>Mark contacted</Button>}
          {(st === 'NEW' || st === 'CONTACTED') && <Button type="primary" onClick={() => act('qualify', {}, 'Lead qualified')}>Qualify</Button>}
          {st === 'QUALIFIED' && <Button type="primary" onClick={() => { fConv.resetFields(); fConv.setFieldsValue({ createOpportunity: true }); setModal('convert'); }}>Convert</Button>}
          {['NEW', 'CONTACTED', 'QUALIFIED'].includes(st) && <Button danger onClick={() => { fDis.resetFields(); setModal('disqualify'); }}>Disqualify</Button>}
          {st === 'DISQUALIFIED' && <Button onClick={() => act('reopen', {}, 'Lead reopened')}>Reopen</Button>}
          {can('lead.all') && st !== 'CONVERTED' && users.length > 0 && <Button onClick={() => { fAssign.resetFields(); setModal('assign'); }}>Assign</Button>}
        </Space>
      )}>
      {lead.duplicateOf && <Alert type="warning" showIcon style={{ marginBottom: 12 }} message="Possible duplicate" description={`Another lead shares this e-mail or phone (${dups?.length ?? 1} match).`} />}
      {st === 'CONVERTED' && <Alert type="success" showIcon style={{ marginBottom: 12 }} message="Converted to an account, contact and opportunity" />}
      <Tabs items={[
        { key: 'info', label: 'Details', children: (
          <Descriptions column={1} size="small" bordered>
            <Descriptions.Item label="Company">{lead.company}</Descriptions.Item>
            <Descriptions.Item label="E-mail">{lead.email}</Descriptions.Item>
            <Descriptions.Item label="Phone">{lead.phone}</Descriptions.Item>
            <Descriptions.Item label="Owner">{lead.ownerName ?? 'Unassigned'}</Descriptions.Item>
            <Descriptions.Item label="Source">{lead.sourceName}</Descriptions.Item>
            <Descriptions.Item label="Campaign">{lead.campaignName ?? '—'}</Descriptions.Item>
            <Descriptions.Item label="Score">{lead.score}</Descriptions.Item>
            <Descriptions.Item label="Estimated value">{money(lead.estimatedValue, lead.currency)}</Descriptions.Item>
            <Descriptions.Item label="Requirements">{lead.requirements}</Descriptions.Item>
            <Descriptions.Item label="Marketing consent">{lead.consentMarketing ? `Yes (${d(lead.consentAt)})` : 'No'}</Descriptions.Item>
            <Descriptions.Item label="Respond by">{dt(lead.responseDueAt)}</Descriptions.Item>
            {lead.disqualifyReason && <Descriptions.Item label="Disqualified because">{lead.disqualifyReason}</Descriptions.Item>}
          </Descriptions>) },
        { key: 'hist', label: 'History', children: (
          <Timeline items={[
            ...(hist?.status ?? []).map((h: any) => ({ key: h.id, at: h.changedAt, children: <span>{h.fromStatus ?? '—'} → <b>{h.toStatus}</b> {h.reason && <i>({h.reason})</i>}<br /><small>{dt(h.changedAt)} {h.changedByName ? `· ${h.changedByName}` : ''}</small></span> })),
            ...(hist?.assignments ?? []).map((h: any) => ({ key: h.id, at: h.assignedAt, color: 'green', children: <span>Assigned to <b>{h.toOwnerName}</b> {h.reason && <i>({h.reason})</i>}<br /><small>{dt(h.assignedAt)}</small></span> })),
          ].sort((a, b) => String(a.at).localeCompare(String(b.at)))} />) },
        ...(can('ai.use') ? [{ key: 'ai', label: 'AI assistant', children: <><AiAssist entity="LEAD" id={id} canDraft /><ScoreFactors leadId={id} /></> }] : []),
        { key: 'dups', label: `Duplicates (${dups?.length ?? 0})`, children: (dups ?? []).map((x) => <p key={x.id}><b>{x.name}</b> · {x.email} · {x.phone} · {tag(x.status)}</p>) },
      ]} />

      <Modal forceRender open={modal === 'disqualify'} title="Disqualify lead" onCancel={() => setModal(null)} onOk={() => fDis.submit()} okButtonProps={{ danger: true }}>
        <Form form={fDis} layout="vertical" onFinish={(v) => act('disqualify', { reason: v.reason }, 'Lead disqualified')}>
          <Form.Item name="reason" label="Reason" rules={[{ required: true }]}><Input.TextArea rows={3} /></Form.Item>
        </Form>
      </Modal>
      <Modal forceRender open={modal === 'assign'} title="Assign lead" onCancel={() => setModal(null)} onOk={() => fAssign.submit()}>
        <Form form={fAssign} layout="vertical" onFinish={(v) => act('assign', v, 'Lead assigned')}>
          <Form.Item name="ownerId" label="New owner" rules={[{ required: true }]}><Select showSearch optionFilterProp="label" options={users.map((u: any) => ({ value: u.id, label: u.fullName }))} /></Form.Item>
          <Form.Item name="reason" label="Reason"><Input /></Form.Item>
        </Form>
      </Modal>
      <Modal forceRender open={modal === 'convert'} title="Convert lead" onCancel={() => setModal(null)} onOk={() => fConv.submit()} okText="Convert">
        <Alert type="info" showIcon style={{ marginBottom: 12 }} message="An existing account with the same name, and an existing contact with the same e-mail or phone, are reused instead of duplicated." />
        <Form form={fConv} layout="vertical" onFinish={async (v) => {
          const ok = await act('convert', { createOpportunity: v.createOpportunity, forceNewAccount: v.forceNewAccount,
            opportunity: v.createOpportunity ? { name: v.oppName || undefined, amount: v.amount ?? undefined, expectedCloseDate: v.close?.format('YYYY-MM-DD') } : undefined }, 'Lead converted');
          if (ok) onClose();
        }}>
          <Form.Item name="createOpportunity" label="Create an opportunity" valuePropName="checked"><Switch /></Form.Item>
          <Form.Item noStyle shouldUpdate={(a, b) => a.createOpportunity !== b.createOpportunity}>
            {({ getFieldValue }) => getFieldValue('createOpportunity') && (
              <>
                <Form.Item name="oppName" label="Opportunity name"><Input placeholder={`${lead.company ?? lead.name} - opportunity`} /></Form.Item>
                <Form.Item name="amount" label="Amount"><InputNumber style={{ width: '100%' }} min={0} /></Form.Item>
                <Form.Item name="close" label="Expected close date"><DatePickerLazy /></Form.Item>
              </>)}
          </Form.Item>
          <Form.Item name="forceNewAccount" label="Always create a new account" valuePropName="checked"><Switch /></Form.Item>
        </Form>
      </Modal>
    </Drawer>
  );
}
import { DatePicker } from 'antd';
const DatePickerLazy = (props: any) => <DatePicker style={{ width: '100%' }} {...props} />;

export default function Leads() {
  const [open, setOpen] = useState<string | null>(null);
  const src = useQuery({ queryKey: ['lead-sources'], queryFn: () => api<{ items: any[] }>('/lead-sources?size=100') });
  const fields: FieldDef[] = [
    { name: 'name', label: 'Name', type: 'text', required: true, max: 200 }, { name: 'company', label: 'Company', type: 'text', max: 200 },
    { name: 'email', label: 'E-mail', type: 'text' }, { name: 'phone', label: 'Phone', type: 'text', max: 40 },
    { name: 'jobTitle', label: 'Job title', type: 'text' }, { name: 'sourceId', label: 'Source', type: 'select', options: sources(src.data?.items ?? []) },
    { name: 'rating', label: 'Rating', type: 'select', options: opts('HOT', 'WARM', 'COLD') }, { name: 'estimatedValue', label: 'Estimated value', type: 'number' },
    { name: 'ownerId', label: 'Owner', type: 'owner', help: 'Leave empty to let the assignment rule choose' },
    { name: 'consentMarketing', label: 'Marketing consent given', type: 'switch' }, { name: 'requirements', label: 'Requirements', type: 'textarea', max: 4000 },
  ];
  return (
    <>
      <ResourcePage resource="leads" title="Leads" perm="lead" fields={fields} onRowOpen={(r) => setOpen(r.id)} defaultSort="-createdAt"
        filters={[{ name: 'status', label: 'Status', type: 'select', options: opts('NEW', 'CONTACTED', 'QUALIFIED', 'DISQUALIFIED', 'CONVERTED') },
          { name: 'rating', label: 'Rating', type: 'select', options: opts('HOT', 'WARM', 'COLD') }, { name: 'ownerId', label: 'Owner', type: 'owner' }]}
        columns={[
          { key: 'name', title: 'Name', sorter: true }, { key: 'company', title: 'Company', sorter: true }, { key: 'email', title: 'E-mail' },
          { key: 'status', title: 'Status', render: tag }, { key: 'rating', title: 'Rating', render: tag }, { key: 'score', title: 'Score', sorter: true, width: 80 },
          { key: 'ownerName', title: 'Owner', render: (v) => v ?? <i>Unassigned</i> }, { key: 'sourceName', title: 'Source' }, { key: 'campaignName', title: 'Campaign', render: (v: any) => v ?? '' },
          { key: 'duplicateOf', title: '', width: 40, render: (v) => (v ? <span title="Possible duplicate">⚠️</span> : null) },
        ]} />
      {open && <LeadDrawer id={open} onClose={() => setOpen(null)} />}
    </>
  );
}
export { RefSelect };
