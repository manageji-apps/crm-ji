import { useState } from 'react';
import { App, Badge, Button, Card, Col, Empty, Form, Input, List, Modal, Popover, Row, Select, Space, Statistic, Table, Tabs, Tag } from 'antd';
import { BellOutlined, PushpinOutlined } from '@ant-design/icons';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { api, useAuth } from '../api';
import Chart from '../components/Chart';
import ResourcePage from '../components/ResourcePage';
import { d, dt, money, opts } from '../format';

export function NotificationBell() {
  const qc = useQueryClient();
  const { data } = useQuery({ queryKey: ['notifications'], refetchInterval: 30000, queryFn: () => api('/notifications?size=15') });
  const read = async () => { await api('/notifications/read-all', { body: {} }); void qc.invalidateQueries({ queryKey: ['notifications'] }); };
  return (
    <Popover trigger="click" placement="bottomRight" title={<Space>Notifications <Button size="small" type="link" onClick={read}>Mark all read</Button></Space>}
      content={<List size="small" style={{ width: 340, maxHeight: 360, overflow: 'auto' }} dataSource={data?.items ?? []} locale={{ emptyText: 'Nothing new' }}
        renderItem={(n: any) => <List.Item><List.Item.Meta title={<span style={{ fontWeight: n.readAt ? 400 : 600 }}>{n.title}</span>} description={<>{n.body}<br /><small>{dt(n.createdAt)}</small></>} /></List.Item>} />}>
      <Badge count={data?.unread ?? 0} size="small"><Button type="text" aria-label="Notifications" icon={<BellOutlined />} /></Badge>
    </Popover>
  );
}

export function Chat() {
  const { message } = App.useApp();
  const qc = useQueryClient();
  const me = useAuth((s) => s.me);
  const [sel, setSel] = useState<string | undefined>();
  const [text, setText] = useState('');
  const [mention, setMention] = useState<string[]>([]);
  const [newOpen, setNewOpen] = useState(false);
  const [form] = Form.useForm();
  const convs = useQuery({ queryKey: ['conversations'], refetchInterval: 15000, queryFn: () => api<any[]>('/conversations') });
  const msgs = useQuery({ queryKey: ['messages', sel], enabled: !!sel, refetchInterval: 5000, queryFn: async () => { const r = await api(`/conversations/${sel}/messages?size=100`); void api(`/conversations/${sel}/read`, { body: {} }).catch(() => {}); return r; } });
  const people = useQuery({ queryKey: ['users-lite'], queryFn: () => api('/users?size=200&status=ACTIVE') });
  const users: any[] = people.data?.items ?? [];
  const send = useMutation({
    mutationFn: () => api(`/conversations/${sel}/messages`, { body: { body: text, mentions: mention } }),
    onSuccess: () => { setText(''); setMention([]); void qc.invalidateQueries({ queryKey: ['messages', sel] }); void qc.invalidateQueries({ queryKey: ['conversations'] }); },
    onError: (e: Error) => message.error(e.message),
  });
  const act = async (fn: () => Promise<unknown>) => { try { await fn(); void qc.invalidateQueries({ queryKey: ['messages', sel] }); } catch (e) { message.error((e as Error).message); } };
  const label = (c: any) => c.name || (c.kind === 'DIRECT' ? c.others : c.kind === 'RECORD' ? `${c.entityType} chat` : 'Conversation');
  const items: any[] = [...(msgs.data?.items ?? [])].reverse();
  return (
    <Row gutter={16}>
      <Col xs={24} md={8}>
        <Card title="Conversations" extra={<Button size="small" type="primary" onClick={() => setNewOpen(true)}>New</Button>} styles={{ body: { padding: 0 } }}>
          <List dataSource={convs.data ?? []} locale={{ emptyText: <Empty description="No conversations yet" /> }} renderItem={(c: any) => (
            <List.Item onClick={() => setSel(c.id)} style={{ cursor: 'pointer', background: sel === c.id ? '#e6f4ff' : undefined, padding: '8px 16px' }}>
              <List.Item.Meta title={<>{label(c)} {Number(c.unread) > 0 && <Badge count={Number(c.unread)} />}</>} description={<Tag>{c.kind}</Tag>} />
            </List.Item>)} />
        </Card>
      </Col>
      <Col xs={24} md={16}>
        <Card title={sel ? label((convs.data ?? []).find((c: any) => c.id === sel) ?? {}) : 'Select a conversation'}>
          {!sel ? <Empty /> : <>
            <div style={{ maxHeight: 420, overflow: 'auto', marginBottom: 12 }}>
              {items.map((m: any) => (
                <div key={m.id} style={{ marginBottom: 10 }}>
                  <b>{m.authorName}</b> <small style={{ color: '#888' }}>{dt(m.createdAt)}{m.editedAt ? ' · edited' : ''}</small> {m.pinned && <PushpinOutlined />}
                  <div>{m.deletedAt ? <i style={{ color: '#999' }}>message deleted</i> : m.body}</div>
                  {!m.deletedAt && <Space size={4}>
                    {['👍', '✅', '❓'].map((e) => <Button key={e} size="small" type="text" onClick={() => act(() => api(`/messages/${m.id}/reactions`, { body: { emoji: e } }))}>{e} {m.reactions?.[e]?.length || ''}</Button>)}
                    <Button size="small" type="text" onClick={() => act(() => api(`/messages/${m.id}/${m.pinned ? 'unpin' : 'pin'}`, { body: {} }))}>{m.pinned ? 'Unpin' : 'Pin'}</Button>
                    {m.authorId === me?.userId && <Button size="small" type="text" danger onClick={() => act(() => api(`/messages/${m.id}`, { method: 'DELETE' }))}>Delete</Button>}
                  </Space>}
                </div>))}
              {!items.length && <Empty description="No messages yet" />}
            </div>
            <Select mode="multiple" placeholder="Mention people" style={{ width: '100%', marginBottom: 8 }} value={mention} onChange={setMention} optionFilterProp="label" options={users.map((u) => ({ value: u.id, label: u.fullName }))} />
            <Input.Search aria-label="message" enterButton="Send" value={text} onChange={(e) => setText(e.target.value)} onSearch={() => text.trim() && send.mutate()} loading={send.isPending} placeholder="Write a message and press Enter" />
          </>}
        </Card>
      </Col>
      <Modal open={newOpen} title="New conversation" onCancel={() => setNewOpen(false)} destroyOnHidden onOk={() => form.submit()}>
        <Form form={form} layout="vertical" initialValues={{ kind: 'PUBLIC' }} onFinish={async (v) => {
          try { const c = await api('/conversations', { body: { kind: v.kind, name: v.name, members: v.members ?? [] } }); setNewOpen(false); setSel(c.id); void qc.invalidateQueries({ queryKey: ['conversations'] }); } catch (e) { message.error((e as Error).message); }
        }}>
          <Form.Item name="kind" label="Type"><Select options={opts('PUBLIC', 'PRIVATE', 'DIRECT')} /></Form.Item>
          <Form.Item name="name" label="Channel name"><Input /></Form.Item>
          <Form.Item name="members" label="People"><Select mode="multiple" optionFilterProp="label" options={users.map((u) => ({ value: u.id, label: u.fullName }))} /></Form.Item>
        </Form>
      </Modal>
    </Row>
  );
}

export function Reports() {
  const { message } = App.useApp();
  const [def, setDef] = useState<any>({ module: 'leads', groupBy: 'status', metric: 'COUNT' });
  const [result, setResult] = useState<any>(null);
  const [chart, setChart] = useState<'TABLE' | 'BAR' | 'LINE' | 'PIE'>('BAR');
  const run = async () => { try { setResult(await api('/reports/run', { body: def })); } catch (e) { message.error((e as Error).message); } };
  const groupFields: Record<string, string[]> = {
    leads: ['status', 'rating', 'sourceId', 'ownerId', 'createdAt', 'territoryId'], accounts: ['type', 'industry', 'city', 'ownerId', 'territoryId'], contacts: ['accountId', 'ownerId', 'optOut'],
    opportunities: ['status', 'stageId', 'ownerId', 'expectedCloseDate', 'forecastCategory'], tasks: ['status', 'priority', 'ownerId'], contracts: ['status', 'endDate', 'ownerId'],
    orders: ['status', 'orderDate', 'ownerId'], subscriptions: ['status', 'billingPeriod', 'renewalDate'], visits: ['status', 'plannedFor', 'ownerId'],
  };
  const num: Record<string, string> = { opportunities: 'amount', orders: 'total', contracts: 'value', subscriptions: 'amount', leads: 'estimatedValue', accounts: 'annualRevenue' };
  const max = Math.max(1, ...(result?.rows ?? []).map((r: any) => Number(r.value)));
  return (
    <Tabs items={[
      { key: 'b', label: 'Report builder', children: (
        <Card>
          <Space wrap style={{ marginBottom: 12 }}>
            <Select aria-label="module" style={{ width: 160 }} value={def.module} onChange={(m) => setDef({ module: m, groupBy: groupFields[m][0], metric: 'COUNT' })} options={Object.keys(groupFields).map((k) => ({ value: k, label: k }))} />
            <Select aria-label="group by" style={{ width: 180 }} allowClear value={def.groupBy} onChange={(g) => setDef({ ...def, groupBy: g })} options={groupFields[def.module].map((k) => ({ value: k, label: `Group by ${k}` }))} />
            {['createdAt', 'expectedCloseDate', 'endDate', 'orderDate', 'renewalDate', 'plannedFor'].includes(def.groupBy) && <Select style={{ width: 120 }} value={def.bucket ?? 'month'} onChange={(b) => setDef({ ...def, bucket: b })} options={opts('day', 'week', 'month', 'quarter', 'year')} />}
            <Select aria-label="metric" style={{ width: 120 }} value={def.metric} onChange={(m) => setDef({ ...def, metric: m, field: m === 'COUNT' ? undefined : num[def.module] })} options={opts('COUNT', 'SUM', 'AVG', 'MIN', 'MAX')} />
            <Select aria-label="chart" style={{ width: 110 }} value={chart} onChange={setChart} options={opts('TABLE', 'BAR', 'LINE', 'PIE')} />
            <Button type="primary" onClick={run}>Run</Button>
            <Button onClick={async () => { try { const b = await api<Blob>('/reports/export', { body: def }); const a = document.createElement('a'); a.href = URL.createObjectURL(b); a.download = `report-${def.module}.csv`; a.click(); } catch (e) { message.error((e as Error).message); } }}>Export CSV</Button>
          </Space>
          {result && <>
            {chart !== 'TABLE' && <Chart kind={chart} title={`${result.metric} by ${def.groupBy ?? 'all'}`} data={(result.rows ?? []).map((r: any) => ({ label: String(r.key ?? '(none)'), value: Number(r.value) }))} />}
            <p>Scope: {result.scope === 'ALL' ? 'all records' : 'your own records'}</p>
            <Table size="small" rowKey={(r: any) => String(r.key)} pagination={false} dataSource={result.rows} columns={[{ title: 'Group', dataIndex: 'key', render: (v) => v ?? '(none)' },
              { title: result.metric, dataIndex: 'value', render: (v) => <div style={{ display: 'flex', gap: 8, alignItems: 'center' }}><div style={{ background: '#1677ff', height: 10, width: `${Math.round((Number(v) / max) * 160)}px` }} />{Number(v).toLocaleString()}</div> }]} />
          </>}
        </Card>) },
      { key: 's', label: 'Saved reports', children: (
        <ResourcePage resource="saved-reports" title="Saved reports" perm="report" writePerm="report.write" deletePerm="report.write"
          rowActions={(r) => <Button size="small" onClick={async () => { try { setResult(await api(`/saved-reports/${r.id}/run`)); message.success('Result shown in the builder tab'); } catch (e) { message.error((e as Error).message); } }}>Run</Button>}
          fields={[{ name: 'name', label: 'Name', type: 'text', required: true }, { name: 'module', label: 'Module', type: 'select', required: true, createOnly: true, options: opts(...Object.keys(groupFields)) },
            { name: 'chart', label: 'Chart', type: 'select', options: opts('TABLE', 'BAR', 'LINE', 'PIE', 'FUNNEL', 'KPI') }, { name: 'shared', label: 'Shared', type: 'switch' },
            { name: 'definition', label: 'Definition (JSON: {"groupBy":"status","metric":"COUNT"})', type: 'json', wide: true }]}
          columns={[{ key: 'name', title: 'Report', sorter: true }, { key: 'module', title: 'Module' }, { key: 'chart', title: 'Chart' }, { key: 'ownerName', title: 'Owner' }]} />) },
    ]} />
  );
}

export function Executive() {
  const { data } = useQuery({ queryKey: ['executive'], queryFn: () => api('/analytics/dashboards/executive') });
  if (!data) return <Card loading />;
  const o = data.opportunities;
  const bar = (rows: any[], label: string, val: string, fmt = (v: any) => String(v)) => {
    const m = Math.max(1, ...rows.map((r) => Number(r[val])));
    return rows.map((r) => <div key={r[label]} style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 4 }}><span style={{ width: 140 }}>{r[label]}</span><div style={{ background: '#1677ff', height: 10, width: `${Math.round((Number(r[val]) / m) * 180)}px` }} /><span>{fmt(r[val])}</span></div>);
  };
  return (
    <>
      <div className="page-head"><h2>Executive dashboard</h2></div>
      <Row gutter={[16, 16]}>
        <Col xs={12} md={6}><Card><Statistic title="Pipeline value" value={money(o.pipelineValue)} /></Card></Col>
        <Col xs={12} md={6}><Card><Statistic title="Weighted pipeline" value={money(o.weightedPipeline)} /></Card></Col>
        <Col xs={12} md={6}><Card><Statistic title="Win rate" value={`${o.winRatePct}%`} /><small>{o.won} won · {o.lost} lost</small></Card></Col>
        <Col xs={12} md={6}><Card><Statistic title="Average deal / cycle" value={money(o.avgDealSize)} /><small>{Math.round(o.avgCycleDays)} days · {o.neglected} neglected</small></Card></Col>
        <Col xs={24} md={12}><Card title="Funnel (default pipeline)">{bar(data.funnel, 'stage', 'deals')}</Card></Col>
        <Col xs={24} md={12}><Card title="Forecast by month (weighted)">{data.forecastByMonth.length ? bar(data.forecastByMonth, 'month', 'weighted', money) : <Empty />}</Card></Col>
        <Col xs={24} md={12}><Card title="Lead sources">{data.leadSources.length ? <Table size="small" pagination={false} rowKey="source" dataSource={data.leadSources} columns={[{ title: 'Source', dataIndex: 'source' }, { title: 'Leads', dataIndex: 'leads' }, { title: 'Converted', dataIndex: 'converted' }, { title: 'Conv. %', dataIndex: 'conversionPct' }]} /> : <Empty />}</Card></Col>
        <Col xs={24} md={12}><Card title="Lead ageing">{bar(data.leadAgeing, 'bucket', 'leads')}</Card></Col>
        <Col xs={24} md={12}><Card title="Won by salesperson">{data.salesByOwner.length ? bar(data.salesByOwner, 'owner', 'value', money) : <Empty />}</Card></Col>
        {data.recurringRevenue && <Col xs={24} md={12}><Card title="Recurring revenue">{data.recurringRevenue.map((r: any) => <div key={r.currency}>{r.currency}: MRR {money(r.mrr, r.currency)} · ARR {money(r.arr, r.currency)}</div>)}{!data.recurringRevenue.length && <Empty />}</Card></Col>}
        {data.contracts && <Col xs={24} md={12}><Card title="Contracts"><Space size="large"><Statistic title="Active" value={data.contracts.active} /><Statistic title="Expiring ≤60d" value={data.contracts.expiring60d} /><Statistic title="In review" value={data.contracts.inReview} /></Space></Card></Col>}
      </Row>
    </>
  );
}
export { d };
