import { useState } from 'react';
import { App, Button, Empty, Space, Table, Typography } from 'antd';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, ApiError } from '../api';
import { dt, money } from '../format';
import { CommentModal, QuoteDetail } from './Quotations';

/** Approver inbox: the steps this user may decide right now. */
export default function Approvals() {
  const { message } = App.useApp();
  const qc = useQueryClient();
  const { data, isFetching } = useQuery({ queryKey: ['inbox'], queryFn: () => api<any[]>('/approvals/inbox'), refetchOnMount: 'always' });
  const [open, setOpen] = useState<string | null>(null);
  const [reject, setReject] = useState<any>(null);
  const done = () => { void qc.invalidateQueries({ queryKey: ['inbox'] }); void qc.invalidateQueries({ queryKey: ['quotations'] }); };
  const decide = async (r: any, action: 'approve' | 'reject', comment?: string) => {
    try { await api(`/quotations/${r.quotationId}/${action}`, { body: { comment, version: r.version } }); message.success(action === 'approve' ? 'Approved' : 'Rejected'); }
    catch (e) { message.error((e as ApiError).message, 6); }
    done();
  };
  return (
    <>
      <div className="page-head"><h2>Approvals</h2><Typography.Text type="secondary">Quotations waiting for your decision</Typography.Text></div>
      <Table rowKey="stepId" loading={isFetching} dataSource={data} pagination={false} locale={{ emptyText: <Empty description="Nothing is waiting for you" /> }}
        columns={[
          { title: 'Quotation', dataIndex: 'number', render: (v, r: any) => <a onClick={() => setOpen(r.quotationId)}>{v}</a> },
          { title: 'Title', dataIndex: 'name' }, { title: 'Account', dataIndex: 'accountName' },
          { title: 'Total', dataIndex: 'total', align: 'right', render: (v, r: any) => money(v, r.currency) },
          { title: 'Max disc.', dataIndex: 'maxDiscountPct', align: 'right', render: (v) => `${Number(v)}%` },
          { title: 'Step', render: (_, r: any) => `${r.stepNo} of ${r.stepCount}` }, { title: 'Rule', dataIndex: 'ruleName' },
          { title: 'Submitted by', dataIndex: 'submittedByName' }, { title: 'When', dataIndex: 'submittedAt', render: dt },
          { title: '', render: (_, r: any) => (
            <Space><Button size="small" type="primary" onClick={() => decide(r, 'approve')}>Approve</Button><Button size="small" danger onClick={() => setReject(r)}>Reject</Button></Space>) },
        ]} />
      <QuoteDetail id={open} onClose={() => { setOpen(null); done(); }} onEdit={() => {}} />
      <CommentModal formName="inboxReject" open={!!reject} title="Reject quotation" label="Reason for rejection (the owner will see this)" required okText="Reject" danger onCancel={() => setReject(null)}
        onOk={async (t) => { const r = reject; setReject(null); await decide(r, 'reject', t); }} />
    </>
  );
}
