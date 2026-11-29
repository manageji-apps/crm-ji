import { ReactNode, useState } from 'react';
import { FontAwesomeIcon } from '@fortawesome/react-fontawesome';
import { IconDefinition } from '@fortawesome/free-solid-svg-icons';

export const PALETTE = ['#257de0', '#f47230', '#00b894', '#f2a600', '#ee7fac', '#6a4ce2', '#008a17', '#ec4647'];
const fmt = (n: number) => n.toLocaleString(undefined, { maximumFractionDigits: 1 });

export type Tone = 'blue' | 'green' | 'orange' | 'red' | 'purple' | 'teal' | 'gold';

/** Gradient KPI tile: Font Awesome icon chip, big value, caption and an optional sparkline. */
export function Kpi({ icon, title, value, sub, tone = 'blue', spark }: { icon: IconDefinition; title: string; value: ReactNode; sub?: ReactNode; tone?: Tone; spark?: number[] }) {
  return (
    <div className={`kpi kpi-${tone}`}>
      <div className="kpi-icon"><FontAwesomeIcon icon={icon} /></div>
      <div className="kpi-body">
        <div className="kpi-title">{title}</div>
        <div className="kpi-value">{value}</div>
        {sub && <div className="kpi-sub">{sub}</div>}
      </div>
      {spark && spark.length > 1 && <Spark values={spark} />}
    </div>
  );
}

export function Spark({ values }: { values: number[] }) {
  const w = 90, h = 34, max = Math.max(1, ...values), min = Math.min(...values, 0);
  const x = (i: number) => (i / (values.length - 1)) * w, y = (v: number) => h - 3 - ((v - min) / (max - min || 1)) * (h - 6);
  return (
    <svg className="kpi-spark" width={w} height={h} aria-hidden>
      <polyline fill="none" stroke="rgba(255,255,255,.9)" strokeWidth={2} strokeLinejoin="round" points={values.map((v, i) => `${x(i)},${y(v)}`).join(' ')} />
    </svg>
  );
}

/** Card with a Font Awesome icon in the title. */
export function Panel({ icon, title, extra, children }: { icon?: IconDefinition; title: string; extra?: ReactNode; children: ReactNode }) {
  return (
    <div className="panel">
      <div className="panel-head"><span>{icon && <FontAwesomeIcon icon={icon} className="panel-ico" />}{title}</span>{extra}</div>
      <div className="panel-body">{children}</div>
    </div>
  );
}

export function Empty0({ text = 'No data yet' }: { text?: string }) {
  return <div className="viz-empty">{text}</div>;
}

/** Donut with centre total, legend and hover tooltips. */
export function Donut({ data, centre, format = fmt }: { data: { label: string; value: number }[]; centre?: string; format?: (n: number) => string }) {
  const [hover, setHover] = useState<number | null>(null);
  const rows = data.filter((d) => d.value > 0);
  const total = rows.reduce((s, d) => s + d.value, 0);
  if (!total) return <Empty0 />;
  const R = 62, r = 40, cx = 70, cy = 70;
  let a0 = -Math.PI / 2;
  return (
    <div className="donut">
      <svg width={140} height={140} role="img" aria-label={rows.map((d) => `${d.label} ${format(d.value)}`).join(', ')}>
        {rows.map((d, i) => {
          const sweep = Math.min(0.9999, d.value / total) * Math.PI * 2, a1 = a0 + sweep, big = sweep > Math.PI ? 1 : 0;
          const p = `M${cx + R * Math.cos(a0)} ${cy + R * Math.sin(a0)} A${R} ${R} 0 ${big} 1 ${cx + R * Math.cos(a1)} ${cy + R * Math.sin(a1)} L${cx + r * Math.cos(a1)} ${cy + r * Math.sin(a1)} A${r} ${r} 0 ${big} 0 ${cx + r * Math.cos(a0)} ${cy + r * Math.sin(a0)} Z`;
          a0 = a1;
          return <path key={d.label} d={p} fill={PALETTE[i % PALETTE.length]} stroke="#fff" strokeWidth={2} opacity={hover === null || hover === i ? 1 : 0.45} onMouseEnter={() => setHover(i)} onMouseLeave={() => setHover(null)}><title>{`${d.label}: ${format(d.value)} (${Math.round((d.value / total) * 100)}%)`}</title></path>;
        })}
        <text x={cx} y={cy - 2} textAnchor="middle" fontSize={(centre ?? format(total)).length > 8 ? 12 : 20} fontWeight={700} fill="#1f2937">{centre ?? format(total)}</text>
        <text x={cx} y={cy + 14} textAnchor="middle" fontSize={10} fill="#8c8c8c">total</text>
      </svg>
      <ul className="legend">
        {rows.map((d, i) => <li key={d.label} onMouseEnter={() => setHover(i)} onMouseLeave={() => setHover(null)}><i style={{ background: PALETTE[i % PALETTE.length] }} />{d.label.replace(/_/g, ' ').toLowerCase()}<b>{format(d.value)}</b></li>)}
      </ul>
    </div>
  );
}

/** Horizontal gradient bars with the value at the end. */
export function HBars({ data, format = fmt, color = PALETTE[0] }: { data: { label: string; value: number; hint?: string }[]; format?: (n: number) => string; color?: string }) {
  const max = Math.max(1, ...data.map((d) => d.value));
  if (!data.length) return <Empty0 />;
  return (
    <div className="hbars">
      {data.map((d) => (
        <div key={d.label} className="hbar" title={d.hint}>
          <span className="hbar-label">{d.label.replace(/_/g, ' ').toLowerCase()}</span>
          <div className="hbar-track"><div className="hbar-fill" style={{ width: `${Math.max(2, (d.value / max) * 100)}%`, background: `linear-gradient(90deg, ${color}, ${color}bb)` }} /></div>
          <b className="hbar-val">{format(d.value)}</b>
        </div>))}
    </div>
  );
}

/** Funnel: each stage is a bar scaled to the largest stage, with the step conversion shown. */
export function Funnel({ data }: { data: { label: string; value: number }[] }) {
  if (!data.length) return <Empty0 />;
  const max = Math.max(1, ...data.map((d) => d.value));
  return (
    <div className="funnel">
      {data.map((d, i) => (
        <div key={d.label} className="funnel-row">
          <div className="funnel-bar" style={{ width: `${Math.max(24, (d.value / max) * 100)}%`, background: PALETTE[i % PALETTE.length] }}>{d.label.replace(/_/g, ' ')}<b>{fmt(d.value)}</b></div>
          {i > 0 && data[i - 1].value > 0 && <small>{Math.round((d.value / data[i - 1].value) * 100)}% of previous</small>}
        </div>))}
    </div>
  );
}

/** Smooth area chart with gradient fill and hover values. */
export function AreaTrend({ data, format = fmt, color = PALETTE[0], height = 220 }: { data: { label: string; value: number }[]; format?: (n: number) => string; color?: string; height?: number }) {
  const [hover, setHover] = useState<number | null>(null);
  if (!data.length) return <Empty0 />;
  const W = 640, H = height, L = 16, R = 16, T = 22, B = 26, iw = W - L - R, ih = H - T - B;
  const max = Math.max(1, ...data.map((d) => d.value));
  const x = (i: number) => L + (data.length === 1 ? iw / 2 : (i / (data.length - 1)) * iw), y = (v: number) => T + ih - (v / max) * ih;
  const pts = data.map((d, i) => [x(i), y(d.value)]);
  const line = pts.map((p, i) => (i === 0 ? `M${p[0]} ${p[1]}` : `C${(pts[i - 1][0] + p[0]) / 2} ${pts[i - 1][1]} ${(pts[i - 1][0] + p[0]) / 2} ${p[1]} ${p[0]} ${p[1]}`)).join(' ');
  const gid = `g${color.slice(1)}${height}`;
  return (
    <svg viewBox={`0 0 ${W} ${H}`} style={{ width: '100%' }} role="img" aria-label={data.map((d) => `${d.label} ${format(d.value)}`).join(', ')} onMouseLeave={() => setHover(null)}>
      <defs><linearGradient id={gid} x1="0" y1="0" x2="0" y2="1"><stop offset="0%" stopColor={color} stopOpacity={0.35} /><stop offset="100%" stopColor={color} stopOpacity={0.02} /></linearGradient></defs>
      {[0.25, 0.5, 0.75, 1].map((f) => <line key={f} x1={L} x2={W - R} y1={T + ih - f * ih} y2={T + ih - f * ih} stroke="#eef0f4" />)}
      <path d={`${line} L${x(data.length - 1)} ${T + ih} L${x(0)} ${T + ih} Z`} fill={`url(#${gid})`} />
      <path d={line} fill="none" stroke={color} strokeWidth={2.5} strokeLinecap="round" />
      {data.map((d, i) => (
        <g key={d.label} onMouseEnter={() => setHover(i)}>
          <rect x={x(i) - iw / data.length / 2} y={T} width={iw / data.length} height={ih} fill="transparent"><title>{`${d.label}: ${format(d.value)}`}</title></rect>
          <circle cx={x(i)} cy={y(d.value)} r={hover === i ? 6 : 4} fill="#fff" stroke={color} strokeWidth={2.5} />
          {(data.length <= 10 || i % Math.ceil(data.length / 10) === 0) && <text x={x(i)} y={H - 8} textAnchor="middle" fontSize={11} fill="#8c8c8c">{d.label}</text>}
          {hover === i && <text x={Math.min(Math.max(x(i), 44), W - 44)} y={Math.max(12, y(d.value) - 12)} textAnchor="middle" fontSize={12} fontWeight={700} fill="#1f2937">{format(d.value)}</text>}
        </g>))}
    </svg>
  );
}

/** Half-circle gauge, e.g. win rate. */
export function Gauge({ value, label, color = PALETTE[2] }: { value: number; label: string; color?: string }) {
  const v = Math.max(0, Math.min(100, value)), C = Math.PI * 52;
  return (
    <svg width={140} height={96} viewBox="0 0 140 96" role="img" aria-label={`${label} ${v}%`}>
      <path d="M18 78 A52 52 0 0 1 122 78" fill="none" stroke="#eef0f4" strokeWidth={14} strokeLinecap="round" />
      <path d="M18 78 A52 52 0 0 1 122 78" fill="none" stroke={color} strokeWidth={14} strokeLinecap="round" strokeDasharray={`${(v / 100) * C} ${C}`} />
      <text x={70} y={70} textAnchor="middle" fontSize={22} fontWeight={700} fill="#1f2937">{Math.round(v)}%</text>
      <text x={70} y={92} textAnchor="middle" fontSize={11} fill="#8c8c8c">{label}</text>
    </svg>
  );
}
