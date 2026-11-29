import { Card, Table } from 'antd';
import { useQuery } from '@tanstack/react-query';
import { faArrowsRotate, faBullseye, faChartLine, faCoins, faFileContract, faFilter, faHourglassHalf, faMedal, faSackDollar, faScaleBalanced, faSeedling, faTriangleExclamation } from '@fortawesome/free-solid-svg-icons';
import { api } from '../api';
import { money } from '../format';
import { AreaTrend, Donut, Funnel, Gauge, HBars, Kpi, Panel, Empty0 } from '../components/Viz';

export function Executive() {
  const { data } = useQuery({ queryKey: ['executive'], queryFn: () => api('/analytics/dashboards/executive') });
  if (!data) return <Card loading />;
  const o = data.opportunities;
  const forecast = data.forecastByMonth.map((r: any) => ({ label: r.month, value: Number(r.weighted) }));
  const rr = data.recurringRevenue ?? [];
  return (
    <>
      <div className="hero">
        <div>
          <h2>Executive dashboard</h2>
          <p>Pipeline health, forecast and revenue at a glance</p>
        </div>
        <div className="hero-stats">
          <div className="hero-stat"><b>{money(o.pipelineValue)}</b><span>pipeline</span></div>
          <div className="hero-stat"><b>{o.won}</b><span>deals won</span></div>
          {rr[0] && <div className="hero-stat"><b>{money(rr[0].arr, rr[0].currency)}</b><span>ARR</span></div>}
        </div>
      </div>

      <div className="kpi-grid">
        <Kpi icon={faSackDollar} tone="blue" title="Pipeline value" value={money(o.pipelineValue)} spark={forecast.map((f: any) => f.value)} />
        <Kpi icon={faScaleBalanced} tone="purple" title="Weighted pipeline" value={money(o.weightedPipeline)} sub="probability-adjusted" />
        <Kpi icon={faMedal} tone="green" title="Win rate" value={`${o.winRatePct}%`} sub={`${o.won} won · ${o.lost} lost`} />
        <Kpi icon={faCoins} tone="gold" title="Average deal / cycle" value={money(o.avgDealSize)} sub={`${Math.round(o.avgCycleDays)} days`} />
        <Kpi icon={faTriangleExclamation} tone={o.neglected ? 'red' : 'teal'} title="Neglected deals" value={o.neglected} sub="no recent activity" />
      </div>

      <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(340px, 1fr))', gap: 16 }}>
        <Panel icon={faFilter} title="Funnel (default pipeline)"><Funnel data={data.funnel.map((r: any) => ({ label: r.stage, value: Number(r.deals) }))} /></Panel>
        <Panel icon={faChartLine} title="Forecast by month (weighted)"><AreaTrend data={forecast} format={(v) => money(v)} color="#6a4ce2" /></Panel>
        <Panel icon={faBullseye} title="Win rate"><div style={{ display: 'grid', placeItems: 'center', padding: 8 }}><Gauge value={Number(o.winRatePct)} label={`${o.won} won / ${o.lost} lost`} /></div></Panel>
        <Panel icon={faSeedling} title="Lead sources">
          {data.leadSources.length ? (
            <Table size="small" pagination={false} rowKey="source" dataSource={data.leadSources} columns={[{ title: 'Source', dataIndex: 'source' }, { title: 'Leads', dataIndex: 'leads' }, { title: 'Converted', dataIndex: 'converted' }, { title: 'Conv. %', dataIndex: 'conversionPct', render: (v) => `${v}%` }]} />
          ) : <Empty0 />}
        </Panel>
        <Panel icon={faSeedling} title="Lead mix"><Donut data={data.leadSources.map((r: any) => ({ label: r.source, value: Number(r.leads) }))} /></Panel>
        <Panel icon={faHourglassHalf} title="Lead ageing"><HBars color="#f47230" data={data.leadAgeing.map((r: any) => ({ label: r.bucket, value: Number(r.leads) }))} /></Panel>
        <Panel icon={faMedal} title="Won by salesperson"><HBars color="#00b894" format={(v) => money(v)} data={data.salesByOwner.map((r: any) => ({ label: r.owner, value: Number(r.value) }))} /></Panel>
        {data.recurringRevenue && (
          <Panel icon={faArrowsRotate} title="Recurring revenue">
            {rr.length ? rr.map((r: any) => (
              <div key={r.currency} style={{ display: 'flex', gap: 28, marginBottom: 8 }}>
                <div><div style={{ color: '#8c8c8c', fontSize: 12 }}>MRR {r.currency}</div><b style={{ fontSize: 22 }}>{money(r.mrr, r.currency)}</b></div>
                <div><div style={{ color: '#8c8c8c', fontSize: 12 }}>ARR {r.currency}</div><b style={{ fontSize: 22 }}>{money(r.arr, r.currency)}</b></div>
              </div>)) : <Empty0 />}
          </Panel>)}
        {data.contracts && (
          <Panel icon={faFileContract} title="Contracts">
            <Donut centre={String(data.contracts.active + data.contracts.expiring60d + data.contracts.inReview)} data={[{ label: 'Active', value: Number(data.contracts.active) }, { label: 'Expiring ≤60d', value: Number(data.contracts.expiring60d) }, { label: 'In review', value: Number(data.contracts.inReview) }]} />
          </Panel>)}
      </div>
    </>
  );
}
