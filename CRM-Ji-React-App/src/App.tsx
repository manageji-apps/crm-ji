import { ReactNode, useState } from 'react';
import { Navigate, Outlet, Route, Routes, useLocation, useNavigate } from 'react-router-dom';
import { Avatar, Dropdown, Layout, Menu, Result, Select, Spin, Typography } from 'antd';
import { ApartmentOutlined, AuditOutlined, BankOutlined, CheckSquareOutlined, ContactsOutlined, DashboardOutlined, FileOutlined, FunnelPlotOutlined, CustomerServiceOutlined, FileTextOutlined, NotificationOutlined, RobotOutlined, SafetyCertificateOutlined, ShoppingOutlined, SettingOutlined, TeamOutlined, UserOutlined } from '@ant-design/icons';
import { useQuery } from '@tanstack/react-query';
import { api, useAuth } from './api';
import Login from './pages/Login';
import Dashboard from './pages/Dashboard';
import Leads from './pages/Leads';
import { Accounts, Contacts, Tasks } from './pages/Simple';
import Opportunities from './pages/Opportunities';
import Documents from './pages/Documents';
import Quotations from './pages/Quotations';
import Approvals from './pages/Approvals';
import Catalog from './pages/Catalog';
import Tickets from './pages/Tickets';
import Campaigns from './pages/Campaigns';
import Assistant from './pages/Assistant';
import PublicForm from './pages/PublicForm';
import Users from './pages/Users';
import Settings, { Audit } from './pages/SettingsAudit';

const NAV: { key: string; label: string; icon: ReactNode; perm?: string }[] = [
  { key: '/', label: 'Dashboard', icon: <DashboardOutlined />, perm: 'report.read' },
  { key: '/leads', label: 'Leads', icon: <FunnelPlotOutlined />, perm: 'lead.read' },
  { key: '/accounts', label: 'Accounts', icon: <BankOutlined />, perm: 'account.read' },
  { key: '/contacts', label: 'Contacts', icon: <ContactsOutlined />, perm: 'contact.read' },
  { key: '/opportunities', label: 'Opportunities', icon: <ApartmentOutlined />, perm: 'opportunity.read' },
  { key: '/quotations', label: 'Quotations', icon: <FileTextOutlined />, perm: 'quote.read' },
  { key: '/approvals', label: 'Approvals', icon: <SafetyCertificateOutlined />, perm: 'quote.approve' },
  { key: '/products', label: 'Products', icon: <ShoppingOutlined />, perm: 'product.read' },
  { key: '/tickets', label: 'Support tickets', icon: <CustomerServiceOutlined />, perm: 'ticket.read' },
  { key: '/campaigns', label: 'Marketing', icon: <NotificationOutlined />, perm: 'campaign.read' },
  { key: '/assistant', label: 'AI assistant', icon: <RobotOutlined />, perm: 'ai.use' },
  { key: '/tasks', label: 'Tasks', icon: <CheckSquareOutlined />, perm: 'activity.read' },
  { key: '/documents', label: 'Documents', icon: <FileOutlined />, perm: 'document.read' },
  { key: '/users', label: 'Users & roles', icon: <TeamOutlined />, perm: 'user.read' },
  { key: '/settings', label: 'Settings', icon: <SettingOutlined /> },
  { key: '/audit', label: 'Audit trail', icon: <AuditOutlined />, perm: 'audit.read' },
];

function GlobalSearch() {
  const [q, setQ] = useState('');
  const nav = useNavigate();
  const { data, isFetching } = useQuery({ queryKey: ['search', q], enabled: q.trim().length >= 2, queryFn: () => api<Record<string, any[]>>(`/search?q=${encodeURIComponent(q.trim())}`) });
  const label: Record<string, string> = { leads: 'Leads', accounts: 'Accounts', contacts: 'Contacts', opportunities: 'Opportunities', tickets: 'Tickets' };
  const route: Record<string, string> = { leads: '/leads', accounts: '/accounts', contacts: '/contacts', opportunities: '/opportunities', tickets: '/tickets' };
  const options = Object.entries(data ?? {}).filter(([, v]) => v.length).map(([k, v]) => ({
    label: label[k], options: v.map((r: any) => ({ value: `${k}|${r.id}`, label: r.number ? `${r.number} · ${r.subject}` : r.name ?? `${r.firstName ?? ''} ${r.lastName}`.trim() })),
  }));
  return (
    <Select showSearch filterOption={false} placeholder="Search leads, accounts, contacts, deals…" style={{ width: 360 }} loading={isFetching} onSearch={setQ}
      options={options} notFoundContent={q.length < 2 ? 'Type at least 2 characters' : 'No results'} value={null as any}
      onSelect={(v: string) => nav(route[v.split('|')[0]])} />
  );
}

function Shell() {
  const { me, can, signOut } = useAuth();
  const loc = useLocation();
  const nav = useNavigate();
  const items = NAV.filter((n) => !n.perm || can(n.perm)).map(({ key, label, icon }) => ({ key, label, icon }));
  const active = items.find((i) => i.key !== '/' && loc.pathname.startsWith(i.key))?.key ?? '/';
  return (
    <Layout style={{ minHeight: '100vh' }}>
      <Layout.Sider breakpoint="lg" collapsedWidth={64} width={220}>
        <div className="brand"><img src="/logo.png" alt="" /><span>CRM Ji</span></div>
        <Menu theme="dark" mode="inline" selectedKeys={[active]} items={items} onClick={(i) => nav(i.key)} />
      </Layout.Sider>
      <Layout>
        <Layout.Header style={{ background: '#fff', display: 'flex', alignItems: 'center', justifyContent: 'space-between', padding: '0 20px' }}>
          <GlobalSearch />
          <Dropdown menu={{ items: [{ key: 'out', label: 'Sign out', onClick: signOut }] }}>
            <span style={{ cursor: 'pointer' }}><Avatar icon={<UserOutlined />} style={{ marginRight: 8 }} />{me?.name} <Typography.Text type="secondary">· {me?.tenant.name}</Typography.Text></span>
          </Dropdown>
        </Layout.Header>
        <Layout.Content style={{ padding: 20 }}><Outlet /></Layout.Content>
      </Layout>
    </Layout>
  );
}

function Guard({ perm, children }: { perm?: string; children: ReactNode }) {
  const can = useAuth((s) => s.can);
  return !perm || can(perm) ? <>{children}</> : <Result status="403" title="No access" subTitle="You do not have permission to open this page." />;
}

function Home() {
  const can = useAuth((s) => s.can);
  return can('report.read') ? <Dashboard /> : <Navigate to={can('activity.read') ? '/tasks' : '/settings'} replace />;
}

export default function App() {
  const { me, ready } = useAuth();
  if (!ready) return <div style={{ display: 'grid', placeItems: 'center', height: '100vh' }}><Spin size="large" /></div>;
  return (
    <Routes>
      <Route path="/login" element={<Login />} />
      <Route path="/f/:key" element={<PublicForm />} />
      {me ? (
        <Route element={<Shell />}>
          <Route index element={<Home />} />
          <Route path="leads" element={<Guard perm="lead.read"><Leads /></Guard>} />
          <Route path="accounts" element={<Guard perm="account.read"><Accounts /></Guard>} />
          <Route path="contacts" element={<Guard perm="contact.read"><Contacts /></Guard>} />
          <Route path="opportunities" element={<Guard perm="opportunity.read"><Opportunities /></Guard>} />
          <Route path="quotations" element={<Guard perm="quote.read"><Quotations /></Guard>} />
          <Route path="approvals" element={<Guard perm="quote.approve"><Approvals /></Guard>} />
          <Route path="products" element={<Guard perm="product.read"><Catalog /></Guard>} />
          <Route path="tickets" element={<Guard perm="ticket.read"><Tickets /></Guard>} />
          <Route path="assistant" element={<Guard perm="ai.use"><Assistant /></Guard>} />
          <Route path="campaigns" element={<Guard perm="campaign.read"><Campaigns /></Guard>} />
          <Route path="tasks" element={<Guard perm="activity.read"><Tasks /></Guard>} />
          <Route path="documents" element={<Guard perm="document.read"><Documents /></Guard>} />
          <Route path="users" element={<Guard perm="user.read"><Users /></Guard>} />
          <Route path="settings" element={<Settings />} />
          <Route path="audit" element={<Guard perm="audit.read"><Audit /></Guard>} />
          <Route path="*" element={<Navigate to="/" replace />} />
        </Route>
      ) : <Route path="*" element={<Navigate to="/login" replace />} />}
    </Routes>
  );
}
