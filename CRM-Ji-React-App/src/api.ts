import { create } from 'zustand';

/* ---------------------------------------------------------------- auth state
 * The access token lives only in memory. The refresh token is kept in sessionStorage so a page reload keeps the
 * session but closing the tab ends it (a deliberate trade-off against localStorage, which any injected script can read). */
export interface Me {
  userId: string; email: string; name: string; permissions: string[]; roles: string[];
  tenant: { id: string; name: string; slug: string; plan: string; locale: string; timezone: string; currency: string };
}
interface AuthState {
  access: string | null; me: Me | null; ready: boolean;
  setSession: (access: string, refresh: string) => Promise<void>;
  signOut: () => void;
  can: (perm: string) => boolean;
}
const RT = 'crm.rt';
export const useAuth = create<AuthState>((set, get) => ({
  access: null, me: null, ready: false,
  async setSession(access, refresh) {
    sessionStorage.setItem(RT, refresh);
    set({ access });
    const me = await api<Me>('/auth/me');
    set({ me, ready: true });
  },
  signOut() {
    const rt = sessionStorage.getItem(RT);
    if (rt) void fetch('/api/v1/auth/logout', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ refreshToken: rt }) });
    sessionStorage.removeItem(RT);
    set({ access: null, me: null, ready: true });
  },
  can: (perm) => !!get().me?.permissions.includes(perm),
}));

export class ApiError extends Error {
  constructor(public status: number, public code: string, message: string, public details: { field: string; message: string }[] = []) { super(message); }
}

let refreshing: Promise<boolean> | null = null;
async function refreshTokens(): Promise<boolean> {
  const rt = sessionStorage.getItem(RT);
  if (!rt) return false;
  refreshing ??= (async () => {
    const r = await fetch('/api/v1/auth/refresh', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ refreshToken: rt }) });
    if (!r.ok) { sessionStorage.removeItem(RT); return false; }
    const t = await r.json();
    sessionStorage.setItem(RT, t.refreshToken);
    useAuth.setState({ access: t.accessToken });
    return true;
  })().finally(() => { refreshing = null; });
  return refreshing;
}

export async function restoreSession() {
  if (await refreshTokens()) {
    try { useAuth.setState({ me: await api<Me>('/auth/me'), ready: true }); return; } catch { /* fall through */ }
  }
  useAuth.setState({ ready: true });
}

export async function api<T = any>(path: string, opts: { method?: string; body?: unknown; form?: FormData; retry?: boolean } = {}): Promise<T> {
  const headers: Record<string, string> = {};
  const { access } = useAuth.getState();
  if (access) headers.Authorization = `Bearer ${access}`;
  if (opts.body !== undefined) headers['Content-Type'] = 'application/json';
  const res = await fetch(`/api/v1${path}`, {
    method: opts.method ?? (opts.body !== undefined || opts.form ? 'POST' : 'GET'), headers,
    body: opts.form ?? (opts.body !== undefined ? JSON.stringify(opts.body) : undefined),
  });
  if (res.status === 401 && opts.retry !== false && !path.startsWith('/auth/')) {
    if (await refreshTokens()) return api<T>(path, { ...opts, retry: false });
    useAuth.getState().signOut();
  }
  if (res.status === 204) return undefined as T;
  const ct = res.headers.get('content-type') ?? '';
  const data = ct.includes('json') ? await res.json() : await res.blob();
  if (!res.ok) throw new ApiError(res.status, data.code ?? 'ERROR', data.message ?? res.statusText, data.details ?? []);
  return data as T;
}

export const qs = (o: Record<string, unknown>) => {
  const p = new URLSearchParams();
  Object.entries(o).forEach(([k, v]) => { if (v !== undefined && v !== null && v !== '') p.set(k, String(v)); });
  const s = p.toString();
  return s ? `?${s}` : '';
};

export interface Page<T = any> { items: T[]; page: number; size: number; total: number }
