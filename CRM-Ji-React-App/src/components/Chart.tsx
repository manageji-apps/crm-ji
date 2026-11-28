import { useState } from 'react';

/** Categorical slots in fixed order (validated light-mode palette); a 9th category is folded into "Other" by the caller. */
const SERIES = ['#257de0', '#f47230', '#00b894', '#f2a600', '#ee7fac', '#008a17', '#6a4ce2', '#ec4647'];
export type ChartKind = 'BAR' | 'LINE' | 'PIE';
export interface Point { label: string; value: number }

const fmt = (n: number) => n.toLocaleString(undefined, { maximumFractionDigits: 2 });

/** Dependency-free SVG chart: one series for bar/line, slices for pie. Each mark has a hover tooltip (<title>); the data table stays next to it for non-visual use. */
export default function Chart({ kind, data, title, height = 240 }: { kind: ChartKind; data: Point[]; title: string; height?: number }) {
  const [hover, setHover] = useState<number | null>(null);
  if (!data.length) return null;
  const W = 640, H = height, L = 48, B = 36, T = 12, R = 12;
  const aria = `${title}: ${data.map((d) => `${d.label} ${fmt(d.value)}`).join(', ')}`;

  if (kind === 'PIE') {
    const rows = data.length > 8 ? [...data.slice(0, 7), { label: 'Other', value: data.slice(7).reduce((s, d) => s + d.value, 0) }] : data;
    const total = rows.reduce((s, d) => s + Math.max(0, d.value), 0) || 1;
    const cx = 110, cy = H / 2, r = Math.min(100, H / 2 - 10);
    let a0 = -Math.PI / 2;
    return (
      <div style={{ display: 'flex', gap: 24, alignItems: 'center', flexWrap: 'wrap' }}>
        <svg role="img" aria-label={aria} width={220} height={H}>
          {rows.map((d, i) => {
            const a1 = a0 + (Math.max(0, d.value) / total) * Math.PI * 2;
            const large = a1 - a0 > Math.PI ? 1 : 0;
            const p = `M${cx} ${cy} L${cx + r * Math.cos(a0)} ${cy + r * Math.sin(a0)} A${r} ${r} 0 ${large} 1 ${cx + r * Math.cos(a1 - 0.0001)} ${cy + r * Math.sin(a1 - 0.0001)} Z`;
            a0 = a1;
            return <path key={d.label} d={p} fill={SERIES[i]} stroke="#fff" strokeWidth={2} opacity={hover === null || hover === i ? 1 : 0.5} onMouseEnter={() => setHover(i)} onMouseLeave={() => setHover(null)}><title>{`${d.label}: ${fmt(d.value)} (${Math.round((d.value / total) * 100)}%)`}</title></path>;
          })}
        </svg>
        <ul style={{ listStyle: 'none', margin: 0, padding: 0 }}>
          {rows.map((d, i) => <li key={d.label} style={{ marginBottom: 4 }}><span style={{ display: 'inline-block', width: 10, height: 10, borderRadius: 2, background: SERIES[i], marginRight: 8 }} />{d.label} <span style={{ color: '#666' }}>{fmt(d.value)} · {Math.round((d.value / total) * 100)}%</span></li>)}
        </ul>
      </div>
    );
  }

  const max = Math.max(1, ...data.map((d) => d.value));
  const iw = W - L - R, ih = H - T - B;
  const x = (i: number) => L + (iw / data.length) * (i + 0.5);
  const y = (v: number) => T + ih - (Math.max(0, v) / max) * ih;
  const ticks = [0, 0.5, 1].map((f) => max * f);
  const bw = Math.min(48, (iw / data.length) * 0.6);
  return (
    <svg role="img" aria-label={aria} viewBox={`0 0 ${W} ${H}`} style={{ width: '100%', maxWidth: W }}>
      {ticks.map((t) => <g key={t}><line x1={L} x2={W - R} y1={y(t)} y2={y(t)} stroke="#efefef" /><text x={L - 6} y={y(t) + 4} textAnchor="end" fontSize={11} fill="#666">{fmt(t)}</text></g>)}
      <line x1={L} x2={W - R} y1={y(0)} y2={y(0)} stroke="#c9c9c9" />
      {kind === 'BAR' && data.map((d, i) => {
        const h = y(0) - y(d.value), rad = Math.min(4, h);
        return (
          <g key={d.label} onMouseEnter={() => setHover(i)} onMouseLeave={() => setHover(null)}>
            <rect x={x(i) - (iw / data.length) / 2} y={T} width={iw / data.length} height={ih} fill="transparent" />
            <path d={`M${x(i) - bw / 2} ${y(0)} V${y(d.value) + rad} Q${x(i) - bw / 2} ${y(d.value)} ${x(i) - bw / 2 + rad} ${y(d.value)} H${x(i) + bw / 2 - rad} Q${x(i) + bw / 2} ${y(d.value)} ${x(i) + bw / 2} ${y(d.value) + rad} V${y(0)} Z`} fill="#257de0" opacity={hover === null || hover === i ? 1 : 0.6} />
            <title>{`${d.label}: ${fmt(d.value)}`}</title>
          </g>);
      })}
      {kind === 'LINE' && <>
        <polyline fill="none" stroke="#257de0" strokeWidth={2} points={data.map((d, i) => `${x(i)},${y(d.value)}`).join(' ')} />
        {data.map((d, i) => <circle key={d.label} cx={x(i)} cy={y(d.value)} r={hover === i ? 5 : 4} fill="#257de0" stroke="#fff" strokeWidth={2} onMouseEnter={() => setHover(i)} onMouseLeave={() => setHover(null)}><title>{`${d.label}: ${fmt(d.value)}`}</title></circle>)}
      </>}
      {data.map((d, i) => (data.length <= 12 || i % Math.ceil(data.length / 12) === 0) && <text key={d.label} x={x(i)} y={H - 14} textAnchor="middle" fontSize={11} fill="#666">{d.label.length > 12 ? d.label.slice(0, 11) + '…' : d.label}</text>)}
    </svg>
  );
}
