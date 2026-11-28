import { useState } from 'react';
import { Alert, App, Button, Card, Form, Input, Tabs } from 'antd';
import { Navigate } from 'react-router-dom';
import { api, ApiError, useAuth } from '../api';

export default function Login() {
  const { message } = App.useApp();
  const { me, setSession } = useAuth();
  const [busy, setBusy] = useState(false), [error, setError] = useState<string | null>(null), [challenge, setChallenge] = useState<string | null>(null);
  if (me) return <Navigate to="/" replace />;

  const run = (path: string) => async (v: any) => {
    setBusy(true); setError(null);
    try {
      const t = await api<any>(path, { body: v });
      if (t.mfaRequired) { setChallenge(t.challengeToken); return; }
      await setSession(t.accessToken, t.refreshToken);
      message.success('Welcome');
    } catch (e) {
      const err = e as ApiError;
      setError(err.details?.length ? err.details.map((d) => `${d.field}: ${d.message}`).join('. ') : err.message);
    } finally { setBusy(false); }
  };
  const verify = async (v: any) => {
    setBusy(true); setError(null);
    try {
      const t = await api<any>('/auth/mfa/verify', { body: { challengeToken: challenge, code: v.code } });
      await setSession(t.accessToken, t.refreshToken);
    } catch (e) {
      const err = e as ApiError;
      if (err.code === 'INVALID_CHALLENGE') setChallenge(null);
      setError(err.message);
    } finally { setBusy(false); }
  };
  const pw = [{ required: true, min: 10, message: 'At least 10 characters with a letter and a digit' }];

  return (
    <div className="auth-wrap">
      <Card className="auth-card">
        <div className="auth-logo"><img src="/logo.png" alt="CRM Ji" /><h2 style={{ margin: '8px 0 0' }}>CRM Ji</h2><span>Modular CRM for growing businesses</span></div>
        {error && <Alert type="error" showIcon message={error} style={{ marginBottom: 12 }} />}
        {challenge ? (
          <Form name="mfa" layout="vertical" onFinish={verify}>
            <Alert type="info" showIcon style={{ marginBottom: 12 }} message="Two-step verification" description="Enter the 6-digit code from your authenticator app, or one of your recovery codes." />
            <Form.Item name="code" label="Code" rules={[{ required: true }]}><Input autoFocus autoComplete="one-time-code" inputMode="text" /></Form.Item>
            <Button type="primary" htmlType="submit" block loading={busy}>Verify</Button>
            <Button type="link" block onClick={() => { setChallenge(null); setError(null); }}>Back to sign in</Button>
          </Form>
        ) : <Tabs centered onChange={() => setError(null)} items={[
          { key: 'in', label: 'Sign in', children: (
            <Form name="login" layout="vertical" onFinish={run('/auth/login')}>
              <Form.Item name="email" label="E-mail" rules={[{ required: true, type: 'email' }]}><Input autoComplete="username" /></Form.Item>
              <Form.Item name="password" label="Password" rules={[{ required: true }]}><Input.Password autoComplete="current-password" /></Form.Item>
              <Button type="primary" htmlType="submit" block loading={busy}>Sign in</Button>
            </Form>) },
          { key: 'reg', label: 'Create organization', children: (
            <Form name="register" layout="vertical" onFinish={run('/auth/register-tenant')}>
              <Form.Item name="organizationName" label="Organization name" rules={[{ required: true }]}><Input /></Form.Item>
              <Form.Item name="adminName" label="Your name" rules={[{ required: true }]}><Input /></Form.Item>
              <Form.Item name="email" label="E-mail" rules={[{ required: true, type: 'email' }]}><Input autoComplete="username" /></Form.Item>
              <Form.Item name="password" label="Password" rules={pw}><Input.Password autoComplete="new-password" /></Form.Item>
              <Button type="primary" htmlType="submit" block loading={busy}>Create organization</Button>
            </Form>) },
          { key: 'inv', label: 'Accept invitation', children: (
            <Form name="invite" layout="vertical" onFinish={run('/auth/accept-invite')}>
              <Form.Item name="token" label="Invitation code" rules={[{ required: true }]}><Input /></Form.Item>
              <Form.Item name="password" label="Choose a password" rules={pw}><Input.Password autoComplete="new-password" /></Form.Item>
              <Button type="primary" htmlType="submit" block loading={busy}>Join</Button>
            </Form>) },
        ]} />}
      </Card>
    </div>
  );
}
