import { useState } from 'react';
import { useParams } from 'react-router-dom';
import { Alert, Button, Card, Checkbox, Form, Input, Result, Spin } from 'antd';
import { useQuery } from '@tanstack/react-query';
import { api, ApiError } from '../api';

/** Public landing form (SRS 5.9). No sign-in; the form key in the address identifies the form, the server decides the tenant. */
export default function PublicForm() {
  const { key = '' } = useParams();
  const [form] = Form.useForm();
  const [done, setDone] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const info = useQuery({ queryKey: ['public-form', key], retry: false, queryFn: () => api<{ name: string; consentText: string; requirePhone: boolean }>(`/public/forms/${key}`) });

  if (info.isLoading) return <div style={{ display: 'grid', placeItems: 'center', height: '100vh' }}><Spin /></div>;
  if (info.isError) return <Result status="404" title="Form not found" subTitle="This form does not exist or is no longer taking responses." />;
  if (done) return <Result status="success" title="Thank you" subTitle={done} />;

  const submit = async (v: any) => {
    setBusy(true); setError(null);
    try {
      const r = await api<{ message: string }>(`/public/forms/${key}/submissions`, { body: { ...v, consent: !!v.consent } });
      setDone(r.message);
    } catch (e) {
      const err = e as ApiError;
      if (err.details?.length) form.setFields(err.details.map((x) => ({ name: x.field, errors: [x.message] })));
      else setError(err.status === 429 ? 'Too many attempts. Please try again in a few minutes.' : err.message);
    } finally { setBusy(false); }
  };

  return (
    <div style={{ maxWidth: 520, margin: '32px auto', padding: '0 16px' }}>
      <Card title={info.data!.name}>
        <Form name="public_form" form={form} layout="vertical" onFinish={submit} requiredMark="optional">
          {error && <Alert type="error" showIcon message={error} style={{ marginBottom: 16 }} />}
          <Form.Item name="name" label="Your name" rules={[{ required: true, message: 'Please enter your name' }]}><Input maxLength={200} autoComplete="name" /></Form.Item>
          <Form.Item name="email" label="E-mail" rules={[{ required: true, message: 'Please enter your e-mail' }, { type: 'email', message: 'Please enter a valid e-mail address' }]}><Input maxLength={254} autoComplete="email" /></Form.Item>
          <Form.Item name="phone" label="Phone" rules={info.data!.requirePhone ? [{ required: true, message: 'Please enter your phone number' }] : []}><Input maxLength={40} autoComplete="tel" /></Form.Item>
          <Form.Item name="company" label="Company"><Input maxLength={200} autoComplete="organization" /></Form.Item>
          <Form.Item name="message" label="How can we help?"><Input.TextArea rows={4} maxLength={4000} /></Form.Item>
          {/* spam trap: hidden from people, filled in by simple bots */}
          <div aria-hidden="true" style={{ position: 'absolute', left: -9999, height: 0, overflow: 'hidden' }}>
            <Form.Item name="website" label="Leave this empty"><Input tabIndex={-1} autoComplete="off" /></Form.Item>
          </div>
          <Form.Item name="consent" valuePropName="checked" rules={[{ validator: (_, v) => (v ? Promise.resolve() : Promise.reject(new Error('Please tick the box to agree to be contacted'))) }]}>
            <Checkbox>{info.data!.consentText}</Checkbox>
          </Form.Item>
          <Button type="primary" htmlType="submit" loading={busy} block>Send</Button>
        </Form>
      </Card>
    </div>
  );
}
