import { Tag } from 'antd';
import dayjs from 'dayjs';

export const money = (v: any, cur = 'INR') => (v === null || v === undefined ? '' : new Intl.NumberFormat('en-IN', { style: 'currency', currency: cur || 'INR', maximumFractionDigits: 0 }).format(Number(v)));
export const dt = (v: any) => (v ? dayjs(v).format('DD MMM YYYY HH:mm') : '');
export const d = (v: any) => (v ? dayjs(v).format('DD MMM YYYY') : '');

const colours: Record<string, string> = {
  NEW: 'blue', CONTACTED: 'cyan', QUALIFIED: 'green', DISQUALIFIED: 'default', CONVERTED: 'purple',
  OPEN: 'blue', WON: 'green', LOST: 'red', COMPLETED: 'green', CANCELLED: 'default',
  HOT: 'red', WARM: 'orange', COLD: 'blue', URGENT: 'red', HIGH: 'orange', NORMAL: 'blue', LOW: 'default',
  ACTIVE: 'green', INVITED: 'gold', DEACTIVATED: 'default', PROSPECT: 'blue', CUSTOMER: 'green', PARTNER: 'purple', INACTIVE: 'default',
  SUCCESS: 'green', DENIED: 'red',
  DRAFT: 'default', PENDING_APPROVAL: 'gold', APPROVED: 'green', REJECTED: 'red', SENT: 'blue', ACCEPTED: 'green', DECLINED: 'red',
  PENDING_CUSTOMER: 'gold', ON_HOLD: 'purple', RESOLVED: 'green', PENDING: 'gold', WAITING: 'default', RECALLED: 'default', SUPERSEDED: 'default',
};
export const tag = (v?: string) => (v ? <Tag color={colours[v] ?? 'default'}>{v.replace(/_/g, ' ')}</Tag> : null);
export const roleLabel = (c: string) => c.replace(/_/g, ' ').toLowerCase().replace(/^./, (x) => x.toUpperCase());
export const opts = (...v: string[]) => v.map((x) => ({ value: x, label: x.replace(/_/g, ' ').toLowerCase().replace(/^./, (c) => c.toUpperCase()) }));
