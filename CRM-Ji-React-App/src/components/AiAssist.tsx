import { useState } from 'react';
import { Alert, App, Button, Card, Input, List, Progress, Space, Tag, Typography } from 'antd';
import { RobotOutlined } from '@ant-design/icons';
import { useQuery } from '@tanstack/react-query';
import { api, ApiError, useAuth } from '../api';
import { tag } from '../format';

export const aiBadge = (r: any) => (
  <Tag color={r.generatedBy === 'MODEL' ? 'purple' : 'default'}>{r.generatedBy === 'MODEL' ? `Written by ${r.model ?? 'a language model'}` : 'Rule-based, no language model'}</Tag>
);

/** Assistant panel for one record: summary, suggested next steps, e-mail draft. Everything is advice; nothing here changes the record. */
export default function AiAssist({ entity, id, canDraft, onUseDraft }: { entity: 'LEAD' | 'OPPORTUNITY' | 'ACCOUNT' | 'TICKET'; id: string; canDraft?: boolean; onUseDraft?: (d: { subject: string; body: string }) => void }) {
  const { message } = App.useApp();
  const can = useAuth((s) => s.can);
  const status = useQuery({ staleTime: 0, queryKey: ['ai-status'], queryFn: () => api<any>('/ai/status'), enabled: can('ai.use') });
  const [summary, setSummary] = useState<any>(), [actions, setActions] = useState<any>(), [draft, setDraft] = useState<any>();
  const [busy, setBusy] = useState<string>(), [instruction, setInstruction] = useState('');
  if (!can('ai.use')) return <Alert type="info" showIcon message="You do not have access to the AI assistant." />;
  if (status.data && !status.data.enabled)
    return <Alert type="info" showIcon message="AI assistance is turned off for your organisation" description={can('ai.admin') ? 'Turn it on under AI assistant → Settings and usage.' : 'An administrator can turn it on.'} />;

  const call = async (key: string, path: string, body: unknown, set: (r: any) => void) => {
    setBusy(key);
    try { set(await api<any>(path, { method: 'POST', body })); }
    catch (e) { message.error((e as ApiError).message); }
    finally { setBusy(undefined); }
  };
  const rec = { entity, id };
  return (
    <Space direction="vertical" style={{ width: '100%' }} size="middle">
      <Alert type="info" showIcon icon={<RobotOutlined />}
        message={status.data?.languageModel ? 'Suggestions are written by a language model and are not checked for truth.' : 'No language model is connected: the text below comes from transparent rules over the record.'}
        description="The assistant only reads what you are allowed to see, and it never changes a record or sends anything." />
      <Space wrap>
        <Button loading={busy === 's'} onClick={() => call('s', '/ai/summarize', rec, setSummary)}>Summarise</Button>
        <Button loading={busy === 'a'} onClick={() => call('a', '/ai/assist', rec, setActions)}>Suggest next steps</Button>
        {canDraft && <Button loading={busy === 'd'} onClick={() => call('d', '/ai/draft-email', { ...rec, instruction: instruction || undefined }, setDraft)}>Draft an e-mail</Button>}
      </Space>
      {canDraft && <Input placeholder="Optional: what should the e-mail say?" value={instruction} onChange={(e) => setInstruction(e.target.value)} maxLength={300} />}
      {summary && (
        <Card size="small" title={<Space>Summary {aiBadge(summary)}</Space>}>
          <Typography.Paragraph style={{ whiteSpace: 'pre-wrap', marginBottom: 0 }}>{summary.summary}</Typography.Paragraph>
          {summary.degraded && <Alert style={{ marginTop: 8 }} type="warning" showIcon message={summary.degraded} />}
        </Card>
      )}
      {actions && (
        <Card size="small" title={<Space>Suggested next steps {aiBadge(actions)}</Space>}>
          {actions.note && <Alert style={{ marginBottom: 8 }} type="warning" showIcon message={actions.note} />}
          <List size="small" dataSource={actions.actions} renderItem={(a: any) => (
            <List.Item><List.Item.Meta title={<Space>{a.title} {tag(a.priority)}</Space>} description={a.reason} /></List.Item>
          )} />
          <Typography.Text type="secondary">These are suggestions. Nothing has been created or changed.</Typography.Text>
        </Card>
      )}
      {draft && (
        <Card size="small" title={<Space>E-mail draft {aiBadge(draft)}</Space>}>
          {draft.note && <Alert style={{ marginBottom: 8 }} type="warning" showIcon message={draft.note} />}
          <Typography.Paragraph><b>Subject:</b> {draft.subject}</Typography.Paragraph>
          <Typography.Paragraph style={{ whiteSpace: 'pre-wrap' }}>{draft.body}</Typography.Paragraph>
          <Space>
            <Button onClick={() => { void navigator.clipboard?.writeText(`Subject: ${draft.subject}\n\n${draft.body}`); message.success('Copied'); }}>Copy</Button>
            {onUseDraft && <Button onClick={() => onUseDraft(draft)}>Use as reply</Button>}
            <Typography.Text type="secondary">Not sent. Review and edit before using it.</Typography.Text>
          </Space>
        </Card>
      )}
    </Space>
  );
}

/** Why a lead has the score it has: each rule, the points earned and the points possible. */
export function ScoreFactors({ leadId }: { leadId: string }) {
  const can = useAuth((s) => s.can);
  const { data } = useQuery({ queryKey: ['lead-score', leadId], enabled: can('ai.use'), queryFn: () => api<any>(`/ai/lead-scoring/leads/${leadId}`) });
  if (!data) return null;
  return (
    <Card size="small" style={{ marginTop: 16 }} title={`Why this lead scores ${data.score} of 100`}>
      {data.factors.map((f: any) => (
        <div key={f.factor} style={{ marginBottom: 6 }}>
          <Space style={{ width: '100%', justifyContent: 'space-between' }}><span>{f.factor}</span><b>{f.points} / {f.possible}</b></Space>
          <Progress percent={Math.round((f.points * 100) / f.possible)} showInfo={false} size="small" />
        </div>
      ))}
      <Typography.Text type="secondary">{data.method}</Typography.Text>
    </Card>
  );
}
