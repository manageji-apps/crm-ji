import { Card, Col, Empty, Progress, Row, Statistic, Table, Tag } from 'antd';
import { useQuery } from '@tanstack/react-query';
import { api } from '../api';
import { d, money } from '../format';

export default function Dashboard() {
  const { data, isLoading } = useQuery({ queryKey: ['dashboard'], queryFn: () => api('/analytics/dashboards/sales') });
  if (isLoading) return <Card loading />;
  if (!data) return <Empty />;
  const o = data.opportunities, l = data.leads, a = data.activities;
  const maxStage = Math.max(1, ...(data.pipelineByStage ?? []).map((s: any) => Number(s.amount)));
  const maxMonth = Math.max(1, ...(data.wonByMonth ?? []).map((s: any) => Number(s.amount)));
  return (
    <>
      <div className="page-head">
        <h2>Sales dashboard</h2>
        <span>
          Showing {data.scope.opportunities === 'ALL' ? 'the whole team' : 'your own records'} · {d(data.period.from)} – {d(data.period.to)}
        </span>
      </div>
      <Row gutter={[16, 16]}>
        {o && <>
          <Col xs={12} md={6}><Card><Statistic title="Open pipeline" value={money(o.openPipelineValue)} /><small>{o.openDeals} open deals</small></Card></Col>
          <Col xs={12} md={6}><Card><Statistic title="Weighted forecast" value={money(o.weightedPipeline)} /></Card></Col>
          <Col xs={12} md={6}><Card><Statistic title="Won this period" value={money(o.wonValue)} /><small>{o.wonCount} deals · win rate {o.winRatePercent}%</small></Card></Col>
        </>}
        {a && <Col xs={12} md={6}><Card><Statistic title="Overdue tasks" value={a.overdueTasks} valueStyle={{ color: a.overdueTasks ? '#cf1322' : undefined }} /><small>{a.dueToday} due today</small></Card></Col>}
        {l && <>
          <Col xs={12} md={6}><Card><Statistic title="New leads" value={l.newLeads} /></Card></Col>
          <Col xs={12} md={6}><Card><Statistic title="Open leads" value={l.openLeads} /></Card></Col>
          <Col xs={12} md={6}><Card><Statistic title="Qualified" value={l.qualified} /></Card></Col>
          <Col xs={12} md={6}><Card><Statistic title="Response overdue" value={l.responseOverdue} valueStyle={{ color: l.responseOverdue ? '#cf1322' : undefined }} /></Card></Col>
        </>}
        {o && <>
          <Col xs={24} md={12}>
            <Card title="Pipeline by stage">
              {(data.pipelineByStage ?? []).map((s: any) => (
                <div key={s.stage} style={{ marginBottom: 10 }}>
                  <div style={{ display: 'flex', justifyContent: 'space-between' }}><span>{s.stage} <Tag>{s.deals}</Tag></span><b>{money(s.amount)}</b></div>
                  <Progress percent={Math.round((Number(s.amount) / maxStage) * 100)} showInfo={false} />
                </div>))}
            </Card>
          </Col>
          <Col xs={24} md={12}>
            <Card title="Won by month">
              {(data.wonByMonth ?? []).length === 0 ? <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="No won deals yet" /> : data.wonByMonth.map((s: any) => (
                <div key={s.month} style={{ marginBottom: 10 }}>
                  <div style={{ display: 'flex', justifyContent: 'space-between' }}><span>{s.month} <Tag>{s.deals}</Tag></span><b>{money(s.amount)}</b></div>
                  <Progress percent={Math.round((Number(s.amount) / maxMonth) * 100)} showInfo={false} strokeColor="#52c41a" />
                </div>))}
            </Card>
          </Col>
          <Col xs={24}>
            <Card title="Largest open opportunities">
              <Table size="small" rowKey="id" pagination={false} dataSource={data.topOpportunities}
                columns={[{ title: 'Opportunity', dataIndex: 'name' }, { title: 'Account', dataIndex: 'accountName' }, { title: 'Amount', dataIndex: 'amount', render: (v, r: any) => money(v, r.currency) },
                  { title: 'Probability', dataIndex: 'probability', render: (v) => `${v}%` }, { title: 'Expected close', dataIndex: 'expectedCloseDate', render: d }]} />
            </Card>
          </Col>
        </>}
        {data.leadsBySource?.length > 0 && (
          <Col xs={24} md={12}>
            <Card title="Leads by source (period)">
              <Table size="small" rowKey="source" pagination={false} dataSource={data.leadsBySource} columns={[{ title: 'Source', dataIndex: 'source' }, { title: 'Leads', dataIndex: 'count' }]} />
            </Card>
          </Col>)}
        {data.leadsByStatus?.length > 0 && (
          <Col xs={24} md={12}>
            <Card title="Leads by status">
              <Table size="small" rowKey="status" pagination={false} dataSource={data.leadsByStatus} columns={[{ title: 'Status', dataIndex: 'status' }, { title: 'Leads', dataIndex: 'count' }]} />
            </Card>
          </Col>)}
      </Row>
    </>
  );
}
