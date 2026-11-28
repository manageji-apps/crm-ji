import { useState } from 'react';
import { Alert, App, Button, Card, Descriptions, Empty, Input, Popconfirm, Space, Statistic, Switch, Table, Tabs, Tag, Typography } from 'antd';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, ApiError, useAuth } from '../api';
import ResourcePage from '../components/ResourcePage';
import { aiBadge } from '../components/AiAssist';
import { dt, opts, tag } from '../format';

/* ---------------------------------------------------------------- ask the knowledge base */
function Ask() {
  const { message } = App.useApp();
  const status = useQuery({ staleTime: 0, queryKey: ['ai-status'], queryFn: () => api<any>('/ai/status') });
  const [q, setQ] = useState(''), [busy, setBusy] = useState(false), [res, setRes] = useState<any>();
  const go = async () => {
    setBusy(true);
    try { setRes(await api<any>('/ai/ask', { method: 'POST', body: { question: q } })); }
    catch (e) { message.error((e as ApiError).message); }
    finally { setBusy(false); }
  };
  return (
    <Space direction="vertical" style={{ width: '100%' }} size="middle">
      {status.data && !status.data.enabled && <Alert type="warning" showIcon message="AI assistance is turned off for your organisation." />}
      <Alert type="info" showIcon message="Answers come only from approved knowledge articles, and every answer shows the articles it used." />
      <Input.Search size="large" placeholder="Ask a question, for example: how long do customers have to return hardware?" enterButton="Ask" loading={busy}
        value={q} onChange={(e) => setQ(e.target.value)} onSearch={go} maxLength={500} />
      {res && (
        <Card title={<Space>{res.answered ? 'Answer' : 'No answer'} {res.answered && aiBadge(res)}</Space>}>
          <Typography.Paragraph style={{ whiteSpace: 'pre-wrap' }}>{res.answer}</Typography.Paragraph>
          {res.degraded && <Alert type="warning" showIcon message={res.degraded} style={{ marginBottom: 8 }} />}
          {res.citations?.length > 0 && (
            <>
              <Typography.Text strong>Sources</Typography.Text>
              {res.citations.map((c: any) => (
                <Card key={c.articleId} size="small" style={{ marginTop: 8 }} title={c.title}><div style={{ whiteSpace: 'pre-wrap' }}>{c.excerpt}</div></Card>
              ))}
            </>
          )}
        </Card>
      )}
    </Space>
  );
}

/* ---------------------------------------------------------------- knowledge articles */
function Knowledge() {
  const { message } = App.useApp();
  const can = useAuth((s) => s.can);
  const qc = useQueryClient();
  const setStatus = async (r: any, status: string, ok: string, reload: () => void) => {
    try { await api(`/knowledge-articles/${r.id}`, { method: 'PATCH', body: { status, version: r.version } }); message.success(ok); reload(); void qc.invalidateQueries({ queryKey: ['knowledge-articles'] }); }
    catch (e) { message.error((e as ApiError).message); }
  };
  return (
    <ResourcePage resource="knowledge-articles" title="Knowledge articles" perm="knowledge" noEdit={!can('knowledge.write')} noCreate={!can('knowledge.write')} noDelete={!can('knowledge.delete')}
      columns={[
        { key: 'title', title: 'Title', sorter: true },
        { key: 'category', title: 'Category' },
        { key: 'status', title: 'Status', render: (v) => tag(v) },
        { key: 'approvedByName', title: 'Approved by' },
        { key: 'updatedAt', title: 'Updated', render: (v) => dt(v) },
      ]}
      fields={[
        { name: 'title', label: 'Title', type: 'text', required: true, max: 200 },
        { name: 'category', label: 'Category', type: 'text', max: 100 },
        { name: 'body', label: 'Article text', type: 'textarea', required: true, wide: true, max: 20000, help: 'Separate topics with a blank line: answers quote the best matching paragraph. Editing an approved article puts it back to draft until it is approved again.' },
      ]}
      filters={[{ name: 'status', label: 'Status', type: 'select', options: opts('DRAFT', 'APPROVED', 'ARCHIVED') }]}
      rowActions={(r, reload) => (
        <Space>
          {r.status === 'DRAFT' && can('knowledge.approve') && (
            <Popconfirm title="Approve this article?" description="The assistant will answer questions from its text." okText="Approve" onConfirm={() => setStatus(r, 'APPROVED', 'Article approved', reload)}>
              <Button size="small" type="link">Approve</Button>
            </Popconfirm>
          )}
          {r.status === 'APPROVED' && can('knowledge.write') && <Button size="small" type="link" onClick={() => setStatus(r, 'ARCHIVED', 'Article archived', reload)}>Archive</Button>}
          {r.status === 'ARCHIVED' && can('knowledge.write') && <Button size="small" type="link" onClick={() => setStatus(r, 'DRAFT', 'Moved back to draft', reload)}>Restore</Button>}
        </Space>
      )} />
  );
}

/* ---------------------------------------------------------------- lead scoring evaluation */
function Scoring() {
  const { data, error } = useQuery({ staleTime: 0, queryKey: ['ai-scoring'], queryFn: () => api<any>('/ai/lead-scoring/evaluation'), retry: false });
  if (error) return <Alert type="warning" showIcon message={(error as ApiError).message} />;
  if (!data) return null;
  const color = data.verdict === 'USEFUL' ? 'success' : data.verdict === 'WEAK' ? 'error' : 'info';
  return (
    <Space direction="vertical" style={{ width: '100%' }} size="middle">
      <Alert type={color} showIcon message={data.verdict === 'NOT_ENOUGH_DATA' ? 'Not enough outcomes to judge the score yet' : data.verdict === 'USEFUL' ? 'The score separates won from lost leads' : 'The score does not separate won from lost leads'} description={data.explanation} />
      <Space size="large">
        <Statistic title="Converted leads" value={data.converted} />
        <Statistic title="Disqualified leads" value={data.disqualified} />
        <Statistic title="Ranking quality (AUC)" value={data.auc ?? '—'} />
      </Space>
      <Table size="small" rowKey="band" pagination={false} dataSource={data.bands}
        columns={[
          { title: 'Score band', dataIndex: 'band' }, { title: 'Leads', dataIndex: 'leads' }, { title: 'Converted', dataIndex: 'converted' },
          { title: 'Disqualified', dataIndex: 'disqualified' }, { title: 'Converted of decided', dataIndex: 'conversionRatePercent', render: (v) => (v == null ? '—' : `${v}%`) },
        ]} />
      <Typography.Text type="secondary">{data.method} AUC is the chance that a converted lead scored higher than a disqualified one: 0.5 means no better than guessing, 1 is perfect.</Typography.Text>
    </Space>
  );
}

/* ---------------------------------------------------------------- settings and usage */
function SettingsUsage() {
  const { message } = App.useApp();
  const qc = useQueryClient();
  const status = useQuery({ staleTime: 0, queryKey: ['ai-status'], queryFn: () => api<any>('/ai/status') });
  const usage = useQuery({ staleTime: 0, queryKey: ['ai-usage'], queryFn: () => api<any>('/ai/usage') });
  const s = status.data, u = usage.data;
  const toggle = async (enabled: boolean) => {
    try { await api('/ai/settings', { method: 'PUT', body: { enabled } }); message.success(enabled ? 'AI assistance turned on' : 'AI assistance turned off'); void qc.invalidateQueries({ queryKey: ['ai-status'] }); }
    catch (e) { message.error((e as ApiError).message); }
  };
  return (
    <Space direction="vertical" style={{ width: '100%' }} size="middle">
      {s && (
        <Card title="Settings">
          <Descriptions column={1} size="small" bordered>
            <Descriptions.Item label="AI assistance for this organisation"><Switch aria-label="Enable AI assistance" checked={s.enabled} onChange={toggle} /> {s.enabled ? 'On' : 'Off'}</Descriptions.Item>
            <Descriptions.Item label="Provider">{s.provider}{s.model ? ` · ${s.model}` : ''}</Descriptions.Item>
            <Descriptions.Item label="Language model connected">{s.languageModel ? 'Yes' : 'No'}</Descriptions.Item>
            <Descriptions.Item label="Prompts leave your servers">{s.promptsLeaveYourServers ? 'Yes, after e-mail addresses and numbers are removed' : 'No'}</Descriptions.Item>
          </Descriptions>
          <Typography.Paragraph type="secondary" style={{ marginTop: 8 }}>{s.note} The provider is chosen by the server configuration (crm.ai.provider), not here.</Typography.Paragraph>
        </Card>
      )}
      {u && (
        <Card title={`Usage, last ${u.sinceDays} days`}>
          <Space size="large" wrap>
            <Statistic title="Requests" value={u.totals.requests} />
            <Statistic title="Answered by a model" value={u.totals.byModel} />
            <Statistic title="No answer found" value={u.totals.noAnswer} />
            <Statistic title="Model failures" value={u.totals.degraded} />
            <Statistic title="Items removed before sending" value={u.totals.redactions} />
            <Statistic title="Average time (ms)" value={u.totals.avgLatencyMs} />
          </Space>
          <Table style={{ marginTop: 16 }} size="small" rowKey="id" pagination={false} locale={{ emptyText: <Empty description="No AI requests yet" /> }} dataSource={u.recent}
            columns={[
              { title: 'When', dataIndex: 'createdAt', render: (v) => dt(v) }, { title: 'Who', dataIndex: 'userName' }, { title: 'Task', dataIndex: 'task' },
              { title: 'About', dataIndex: 'entity' }, { title: 'By', dataIndex: 'generatedBy', render: (v) => tag(v) }, { title: 'Result', dataIndex: 'status', render: (v) => tag(v) },
              { title: 'ms', dataIndex: 'latencyMs' },
            ]} />
          <Typography.Text type="secondary">Questions, prompts and answers are not stored in this log.</Typography.Text>
        </Card>
      )}
    </Space>
  );
}

export default function Assistant() {
  const can = useAuth((s) => s.can);
  return (
    <>
      <Typography.Title level={3}>AI assistant</Typography.Title>
      <Tabs items={[
        { key: 'ask', label: 'Ask', children: <Ask /> },
        ...(can('knowledge.read') ? [{ key: 'kb', label: 'Knowledge', children: <Knowledge /> }] : []),
        ...(can('report.read') && can('lead.all') ? [{ key: 'score', label: 'Lead scoring', children: <Scoring /> }] : []),
        ...(can('ai.admin') ? [{ key: 'set', label: 'Settings and usage', children: <SettingsUsage /> }] : []),
      ]} />
    </>
  );
}
