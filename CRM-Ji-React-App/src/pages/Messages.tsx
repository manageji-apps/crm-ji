import { useState } from 'react';
import { Alert, App, Button, Card, Form, Input, Select, Table } from 'antd';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, useAuth } from '../api';
import { dt, tag } from '../format';
import { RefSelect } from '../components/ResourcePage';

/** SMS / WhatsApp / e-mail to contacts, with the full conversation history. Opted-out contacts and STOP replies are blocked by the server. */
export default function Messages() {
  const { message } = App.useApp();
  const qc = useQueryClient();
  const can = useAuth((s) => s.can);
  const [contactId, setContactId] = useState<string | undefined>();
  const [channel, setChannel] = useState('SMS');
  const [form] = Form.useForm();
  const cfg = useQuery({ queryKey: ['channel-config'], queryFn: () => api<any>('/channels/config') });
  const list = useQuery({ queryKey: ['channel-messages', contactId], queryFn: () => api<any[]>(`/channels/messages${contactId ? `?contactId=${contactId}` : ''}`), staleTime: 0 });
  const delivers = channel === 'EMAIL' ? cfg.data?.emailDelivers : cfg.data?.smsWhatsappDelivers;
  return (
    <>
      <div className="page-head"><h2>Messages</h2></div>
      {cfg.data && !delivers && <Alert type="warning" showIcon style={{ marginBottom: 12 }} message={`No ${channel === 'EMAIL' ? 'mail server' : 'SMS / WhatsApp gateway'} is connected: messages are recorded here but not delivered.`} />}
      {can('channel.send') && (
        <Card title="Send a message" style={{ marginBottom: 16 }}>
          <Form form={form} layout="vertical" initialValues={{ channel: 'SMS' }} onFinish={async (v) => {
            try { const r = await api('/channels/send', { body: { ...v, contactId } }); message.success(r.delivered ? 'Sent' : 'Recorded (not delivered: no gateway)'); form.resetFields(['body', 'subject']); qc.invalidateQueries({ queryKey: ['channel-messages'] }); }
            catch (e) { message.error((e as Error).message); }
          }}>
            <Form.Item name="channel" label="Channel"><Select aria-label="channel" onChange={setChannel} options={['SMS', 'WHATSAPP', 'EMAIL'].map((v) => ({ value: v, label: v }))} /></Form.Item>
            <Form.Item label="Contact"><RefSelect resource="contacts" value={contactId} onChange={setContactId} label={(r: any) => `${r.firstName ?? ''} ${r.lastName}`.trim()} placeholder="Find a contact (or type a number below)" /></Form.Item>
            {!contactId && <Form.Item name="to" label={channel === 'EMAIL' ? 'E-mail address' : 'Phone (international format)'}><Input aria-label="to" /></Form.Item>}
            {channel === 'EMAIL' && <Form.Item name="subject" label="Subject"><Input aria-label="subject" /></Form.Item>}
            <Form.Item name="body" label="Message" rules={[{ required: true }]}><Input.TextArea aria-label="message body" rows={3} maxLength={channel === 'EMAIL' ? 10000 : 1000} showCount /></Form.Item>
            <Button type="primary" htmlType="submit">Send</Button>
          </Form>
        </Card>)}
      <Card title={contactId ? 'Conversation with this contact' : 'Recent messages'}>
        <Table size="small" rowKey="id" dataSource={list.data ?? []} loading={list.isLoading} pagination={{ pageSize: 15 }} columns={[
          { title: 'When', dataIndex: 'createdAt', render: dt }, { title: 'Channel', dataIndex: 'channel' }, { title: 'Dir.', dataIndex: 'direction', render: (v) => (v === 'OUT' ? 'Sent' : 'Received') },
          { title: 'Address', dataIndex: 'address' }, { title: 'Message', dataIndex: 'body', ellipsis: true }, { title: 'Status', dataIndex: 'status', render: tag }, { title: 'By', dataIndex: 'sentByName' }]} />
      </Card>
    </>
  );
}
