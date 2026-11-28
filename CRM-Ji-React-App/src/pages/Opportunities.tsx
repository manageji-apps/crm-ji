import { useState } from 'react';
import { App, Card, Empty, Form, Input, Modal, Radio, Select, Space, Tag, Typography } from 'antd';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, ApiError, useAuth } from '../api';
import ResourcePage from '../components/ResourcePage';
import { d, money, tag } from '../format';

function Board() {
  const { message } = App.useApp();
  const qc = useQueryClient();
  const can = useAuth((s) => s.can);
  const pipelines = useQuery({ queryKey: ['pipelines'], queryFn: () => api<any[]>('/pipelines') });
  const [pipeline, setPipeline] = useState<string | undefined>();
  const pid = pipeline ?? pipelines.data?.find((p) => p.isDefault)?.id ?? pipelines.data?.[0]?.id;
  const board = useQuery({ queryKey: ['board', pid], enabled: !!pid, refetchOnMount: 'always', queryFn: () => api(`/pipelines/${pid}/board`) });
  const [over, setOver] = useState<string | null>(null);
  const [lost, setLost] = useState<{ opp: any; stage: any } | null>(null);
  const [form] = Form.useForm();

  const move = async (opp: any, stage: any, extra: Record<string, unknown> = {}) => {
    try {
      await api(`/opportunities/${opp.id}/stage`, { body: { stageId: stage.id, version: opp.version, ...extra } });
      message.success(`Moved to ${stage.name}`);
      void qc.invalidateQueries({ queryKey: ['board'] }); void qc.invalidateQueries({ queryKey: ['opportunities'] }); void qc.invalidateQueries({ queryKey: ['dashboard'] });
    } catch (e) {
      const err = e as ApiError;
      if (err.code === 'VERSION_CONFLICT') void qc.invalidateQueries({ queryKey: ['board'] });
      message.error(err.details?.length ? err.details.map((x) => `${x.field}: ${x.message}`).join('; ') : err.message, 6);
    }
  };
  const drop = (stage: any, e: React.DragEvent) => {
    e.preventDefault(); setOver(null);
    const opp = JSON.parse(e.dataTransfer.getData('opp'));
    if (opp.stageId === stage.id) return;
    if (stage.stageType === 'LOST') { form.resetFields(); setLost({ opp, stage }); } else void move(opp, stage);
  };

  return (
    <>
      <Space style={{ marginBottom: 12 }}>
        <span>Pipeline:</span>
        <Select style={{ width: 240 }} value={pid} onChange={setPipeline} options={(pipelines.data ?? []).map((p) => ({ value: p.id, label: p.name }))} />
        <Typography.Text type="secondary">{can('opportunity.write') ? 'Drag a card to another column to change its stage.' : 'Read-only view.'}</Typography.Text>
      </Space>
      <div className="kanban">
        {(board.data?.stages ?? []).map((s: any) => (
          <div key={s.id} className={`kanban-col${over === s.id ? ' over' : ''}`} onDragOver={(e) => { e.preventDefault(); setOver(s.id); }} onDragLeave={() => setOver(null)} onDrop={(e) => drop(s, e)}>
            <div style={{ padding: '4px 6px 8px', fontWeight: 600 }}>
              {s.name} <Tag>{s.opportunities.length}</Tag><br /><small style={{ fontWeight: 400 }}>{money(s.total)} · {s.probability}%</small>
            </div>
            {s.opportunities.length === 0 && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="" />}
            {s.opportunities.map((o: any) => (
              <div key={o.id} className="kanban-card" draggable={can('opportunity.write') && o.status === 'OPEN'}
                onDragStart={(e) => e.dataTransfer.setData('opp', JSON.stringify({ ...o, stageId: s.id }))}>
                <b>{o.name}</b><br />{o.accountName}<br />
                <Space size={4} wrap>{money(o.amount, o.currency)}{o.expectedCloseDate && <small>· {d(o.expectedCloseDate)}</small>}{o.status !== 'OPEN' && tag(o.status)}</Space>
                {o.ownerName && <div><small>{o.ownerName}</small></div>}
              </div>
            ))}
          </div>
        ))}
      </div>
      <Modal forceRender open={!!lost} title="Close as lost" okText="Mark lost" okButtonProps={{ danger: true }} onCancel={() => setLost(null)} onOk={() => form.submit()}>
        <Form form={form} layout="vertical" onFinish={async (v) => { const l = lost!; setLost(null); await move(l.opp, l.stage, { lostReason: v.lostReason }); }}>
          <Form.Item name="lostReason" label="Why was it lost?" rules={[{ required: true }]}><Input.TextArea rows={3} /></Form.Item>
        </Form>
      </Modal>
    </>
  );
}

export default function Opportunities() {
  const [view, setView] = useState<'board' | 'table'>('board');
  const [stageOpen, setStageOpen] = useState<any>(null);
  return (
    <>
      <Radio.Group value={view} onChange={(e) => setView(e.target.value)} optionType="button" style={{ marginBottom: 12 }}
        options={[{ value: 'board', label: 'Board' }, { value: 'table', label: 'Table' }]} />
      {view === 'board' ? <Card title="Opportunities"><Board /></Card> : (
        <ResourcePage resource="opportunities" title="Opportunities" perm="opportunity" defaultSort="-createdAt" onRowOpen={setStageOpen}
          filters={[{ name: 'status', label: 'Status', type: 'select', options: [{ value: 'OPEN', label: 'Open' }, { value: 'WON', label: 'Won' }, { value: 'LOST', label: 'Lost' }] }, { name: 'ownerId', label: 'Owner', type: 'owner' }]}
          fields={[
            { name: 'name', label: 'Name', type: 'text', required: true, wide: true },
            { name: 'accountId', label: 'Account', type: 'ref', required: true, ref: { resource: 'accounts', label: (r) => r.name, initial: (r) => r?.accountName } },
            { name: 'primaryContactId', label: 'Primary contact', type: 'ref', ref: { resource: 'contacts', label: (r) => `${r.firstName ?? ''} ${r.lastName}`.trim() } },
            { name: 'amount', label: 'Amount', type: 'number' }, { name: 'expectedCloseDate', label: 'Expected close', type: 'date' },
            { name: 'forecastCategory', label: 'Forecast', type: 'select', options: ['PIPELINE', 'BEST_CASE', 'COMMIT', 'OMITTED'].map((v) => ({ value: v, label: v.replace('_', ' ') })) },
            { name: 'ownerId', label: 'Owner', type: 'owner' }, { name: 'competitor', label: 'Competitor', type: 'text' },
            { name: 'nextAction', label: 'Next action', type: 'text', wide: true }, { name: 'description', label: 'Description', type: 'textarea' },
          ]}
          columns={[
            { key: 'name', title: 'Opportunity', sorter: true }, { key: 'accountName', title: 'Account' }, { key: 'stageName', title: 'Stage' },
            { key: 'amount', title: 'Amount', sorter: true, render: (v, r) => money(v, r.currency) }, { key: 'probability', title: 'Prob.', render: (v) => `${v}%` },
            { key: 'expectedCloseDate', title: 'Close', sorter: true, render: d }, { key: 'status', title: 'Status', render: tag }, { key: 'ownerName', title: 'Owner' },
          ]} />
      )}
      <Modal open={!!stageOpen} title={stageOpen?.name} footer={null} onCancel={() => setStageOpen(null)}>
        <p>Stage: <b>{stageOpen?.stageName}</b> · {tag(stageOpen?.status)}</p>
        <p>Use the board view to move this opportunity between stages.</p>
      </Modal>
    </>
  );
}
