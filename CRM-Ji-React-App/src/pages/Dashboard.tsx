import { Card, Col, Empty, Row, Table, Tag } from 'antd';
import { useQuery } from '@tanstack/react-query';
import { faBullseye, faChartLine, faCircleCheck, faClockRotateLeft, faFilter, faFire, faHandshake, faListCheck, faSackDollar, faSeedling, faTrophy, faUserPlus, faUsers, faBolt } from '@fortawesome/free-solid-svg-icons';
import { api } from '../api';
import { d, money } from '../format';
import { AreaTrend, Donut, Funnel, Gauge, HBars, Kpi, Panel } from '../components/Viz';

export default function Dashboard() {
  const { data, isLoading } = useQuery({ queryKey: ['dashboard'], queryFn: () => api('/analytics/dashboards/sales') });
  if (isLoading) return <Card loading />;
  if (!data) return <Empty />;
  const o = data.opportunities, l = data.leads, a = data.activities;
  const stages = (data.pipelineByStage ?? []).map((s: any) => ({ label: s.stage, value: Number(s.amount) }));
  const won = (data.wonByMonth ?? []).map((s: any) => ({ label: s.month, value: Number(s.amount) }));
  return (
    <>
      <div className="hero">
        <div>
          <h2 role="heading" aria-level={2}>Sales dashboard</h2>
          <p>Showing {data.scope.opportunities === 'ALL' ? 'the whole team' : 'your own records'} · {d(data.period.from)} – {d(data.period.to)}</p>
        </div>
        {o && (
          <div className="hero-stats">
            <div className="hero-stat"><b>{money(o.wonValue)}</b><span>won this period</span></div>
            <div className="hero-stat"><b>{o.openDeals}</b><span>open deals</span></div>
            <div className="hero-stat"><b>{o.winRatePercent}%</b><span>win rate</span></div>
          </div>)}
      </div>

      <div className="kpi-grid">
        {o && <>
          <Kpi icon={faSackDollar} tone="blue" title="Open pipeline" value={money(o.openPipelineValue)} sub={`${o.openDeals} open deals`} spark={stages.map((s: any) => s.value)} />
          <Kpi icon={faBullseye} tone="purple" title="Weighted forecast" value={money(o.weightedPipeline)} sub="probability-adjusted" />
          <Kpi icon={faTrophy} tone="green" title="Won this period" value={money(o.wonValue)} sub={`${o.wonCount} deals · win rate ${o.winRatePercent}%`} spark={won.map((s: any) => s.value)} />
        </>}
        {a && <Kpi icon={faClockRotateLeft} tone={a.overdueTasks ? 'red' : 'teal'} title="Overdue tasks" value={a.overdueTasks} sub={`${a.dueToday} due today`} />}
        {l && <>
          <Kpi icon={faUserPlus} tone="teal" title="New leads" value={l.newLeads} />
          <Kpi icon={faUsers} tone="orange" title="Open leads" value={l.openLeads} />
          <Kpi icon={faCircleCheck} tone="green" title="Qualified" value={l.qualified} />
          <Kpi icon={faBolt} tone={l.responseOverdue ? 'red' : 'gold'} title="Response overdue" value={l.responseOverdue} />
        </>}
      </div>

      <Row gutter={[16, 16]}>
        {o && <>
          <Col xs={24} lg={14}><Panel icon={faChartLine} title="Won revenue by month"><AreaTrend data={won} format={(v) => money(v)} color="#00b894" /></Panel></Col>
          <Col xs={24} lg={10}><Panel icon={faFilter} title="Pipeline by stage"><Donut data={stages} format={(v) => money(v)} centre={money(o.openPipelineValue)} /></Panel></Col>
          <Col xs={24} lg={10}><Panel icon={faHandshake} title="Deals per stage"><HBars data={(data.pipelineByStage ?? []).map((s: any) => ({ label: s.stage, value: Number(s.deals), hint: money(s.amount) }))} /></Panel></Col>
          <Col xs={24} lg={14}>
            <Panel icon={faFire} title="Largest open opportunities">
              <Table size="small" rowKey="id" pagination={false} dataSource={data.topOpportunities}
                columns={[{ title: 'Opportunity', dataIndex: 'name' }, { title: 'Account', dataIndex: 'accountName' }, { title: 'Amount', dataIndex: 'amount', render: (v, r: any) => <b>{money(v, r.currency)}</b> },
                  { title: 'Probability', dataIndex: 'probability', render: (v) => <Tag color={v >= 70 ? 'green' : v >= 40 ? 'gold' : 'default'}>{v}%</Tag> }, { title: 'Expected close', dataIndex: 'expectedCloseDate', render: d }]} />
            </Panel>
          </Col>
          <Col xs={24} md={8}><Panel icon={faBullseye} title="Win rate"><div style={{ display: 'grid', placeItems: 'center' }}><Gauge value={Number(o.winRatePercent)} label="of closed deals" /></div></Panel></Col>
        </>}
        {data.leadsBySource?.length > 0 && <Col xs={24} md={8}><Panel icon={faSeedling} title="Leads by source"><Donut data={data.leadsBySource.map((s: any) => ({ label: s.source, value: Number(s.count) }))} /></Panel></Col>}
        {data.leadsByStatus?.length > 0 && <Col xs={24} md={8}><Panel icon={faListCheck} title="Leads by status"><HBars color="#6a4ce2" data={data.leadsByStatus.map((s: any) => ({ label: s.status, value: Number(s.count) }))} /></Panel></Col>}
      </Row>
    </>
  );
}
