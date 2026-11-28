import { useEffect, useState } from 'react';
import { Alert, App, Button, Card, Input, Space, Typography } from 'antd';
import { useQuery } from '@tanstack/react-query';
import QRCode from 'qrcode';
import { api } from '../api';

/** Two-step verification with an authenticator app (TOTP) and one-time recovery codes. */
export default function Security() {
  const { message } = App.useApp();
  const { data, refetch } = useQuery({ queryKey: ['mfa'], queryFn: () => api<{ enabled: boolean; recoveryCodesLeft: number }>('/auth/mfa'), staleTime: 0 });
  const [setup, setSetup] = useState<{ secret: string; otpauthUri: string } | null>(null);
  const [qr, setQr] = useState('');
  const [code, setCode] = useState(''), [password, setPassword] = useState('');
  const [codes, setCodes] = useState<string[] | null>(null);
  useEffect(() => { if (setup) QRCode.toDataURL(setup.otpauthUri, { margin: 1, width: 192 }).then(setQr); else setQr(''); }, [setup]);
  const fail = (e: unknown) => message.error((e as Error).message);

  return (
    <Card title="Two-step verification" style={{ maxWidth: 640 }}>
      {codes && <Alert type="warning" showIcon style={{ marginBottom: 16 }} message="Save your recovery codes now" description={<>
        <p>Each code works once if you lose your phone. They will not be shown again.</p>
        <pre aria-label="recovery codes" style={{ columns: 2 }}>{codes.join('\n')}</pre>
        <Button size="small" onClick={() => setCodes(null)}>I have saved them</Button></>} />}
      {data?.enabled ? (
        <Space direction="vertical" style={{ width: '100%' }}>
          <Alert type="success" showIcon message="Two-step verification is on" description={`${data.recoveryCodesLeft} recovery codes left.`} />
          <Typography.Text>To turn it off, confirm your password and a current code.</Typography.Text>
          <Input.Password aria-label="password" placeholder="Password" value={password} onChange={(e) => setPassword(e.target.value)} />
          <Input aria-label="code" placeholder="6-digit code or recovery code" value={code} onChange={(e) => setCode(e.target.value)} />
          <Button danger onClick={async () => { try { await api('/auth/mfa/disable', { body: { password, code } }); message.success('Turned off'); setPassword(''); setCode(''); refetch(); } catch (e) { fail(e); } }}>Turn off</Button>
        </Space>
      ) : setup ? (
        <Space direction="vertical" style={{ width: '100%' }}>
          <Typography.Text>1. Scan this code with an authenticator app (Google Authenticator, Microsoft Authenticator, Authy…).</Typography.Text>
          {qr && <img src={qr} alt="QR code for the authenticator app" width={192} height={192} />}
          <Typography.Text type="secondary">Cannot scan? Enter this key manually: <code>{setup.secret}</code></Typography.Text>
          <Typography.Text>2. Enter the 6-digit code it shows.</Typography.Text>
          <Input aria-label="code" inputMode="numeric" maxLength={6} value={code} onChange={(e) => setCode(e.target.value)} style={{ width: 160 }} />
          <Space>
            <Button type="primary" onClick={async () => { try { const r = await api('/auth/mfa/enable', { body: { code } }); setCodes(r.recoveryCodes); setSetup(null); setCode(''); refetch(); } catch (e) { fail(e); } }}>Turn on</Button>
            <Button onClick={() => setSetup(null)}>Cancel</Button>
          </Space>
        </Space>
      ) : (
        <Space direction="vertical">
          <Typography.Text>Add a second step to sign-in: after your password you will be asked for a code from an app on your phone.</Typography.Text>
          <Button type="primary" onClick={async () => { try { setSetup(await api('/auth/mfa/setup', { body: {} })); } catch (e) { fail(e); } }}>Set up</Button>
        </Space>
      )}
    </Card>
  );
}
