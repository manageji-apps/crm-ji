import { useState } from 'react';
import { App, Button, Popconfirm, Select, Space, Table, Tag, Upload } from 'antd';
import { DeleteOutlined, DownloadOutlined, UploadOutlined } from '@ant-design/icons';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, Page, qs, useAuth } from '../api';
import { dt } from '../format';

const size = (n: number) => (n > 1048576 ? `${(n / 1048576).toFixed(1)} MB` : `${Math.ceil(n / 1024)} KB`);

export default function Documents() {
  const { message } = App.useApp();
  const qc = useQueryClient();
  const can = useAuth((s) => s.can);
  const me = useAuth((s) => s.me);
  const [page, setPage] = useState(0);
  const [visibility, setVisibility] = useState<'RESTRICTED' | 'TENANT'>('RESTRICTED');
  const { data, isFetching } = useQuery({ queryKey: ['documents', page], queryFn: () => api<Page>(`/documents${qs({ page, size: 20 })}`) });

  const download = async (r: any) => {
    try {
      const blob: Blob = await api(`/documents/${r.id}/download`);
      const a = document.createElement('a'); a.href = URL.createObjectURL(blob); a.download = r.name; a.click(); URL.revokeObjectURL(a.href);
    } catch (e) { message.error((e as Error).message); }
  };
  return (
    <>
      <div className="page-head">
        <h2>Documents</h2>
        {can('document.write') && (
          <Space>
            <Select value={visibility} onChange={setVisibility} style={{ width: 230 }}
              options={[{ value: 'RESTRICTED', label: 'Only me and document managers' }, { value: 'TENANT', label: 'Everyone who can read documents' }]} />
            <Upload showUploadList={false} accept=".pdf,.doc,.docx,.xls,.xlsx,.ppt,.pptx,.txt,.csv,.png,.jpg,.jpeg,.gif"
              customRequest={async ({ file, onSuccess, onError }) => {
                const f = new FormData(); f.append('file', file as File); f.append('visibility', visibility);
                try { await api('/documents', { form: f }); message.success('Uploaded'); void qc.invalidateQueries({ queryKey: ['documents'] }); onSuccess?.({}); }
                catch (e) { message.error((e as Error).message); onError?.(e as Error); }
              }}>
              <Button type="primary" icon={<UploadOutlined />}>Upload</Button>
            </Upload>
          </Space>)}
      </div>
      <Table rowKey="id" loading={isFetching} dataSource={data?.items} pagination={{ current: page + 1, pageSize: 20, total: data?.total, onChange: (p) => setPage(p - 1) }}
        columns={[
          { title: 'Name', dataIndex: 'name' }, { title: 'Version', dataIndex: 'versionNo', width: 90, render: (v) => `v${v}` },
          { title: 'Size', dataIndex: 'sizeBytes', render: size }, { title: 'Access', dataIndex: 'visibility', render: (v) => <Tag color={v === 'TENANT' ? 'green' : 'default'}>{v === 'TENANT' ? 'Shared' : 'Restricted'}</Tag> },
          { title: 'Uploaded', dataIndex: 'createdAt', render: dt },
          { title: '', render: (_, r: any) => (
            <Space>
              <Button size="small" icon={<DownloadOutlined />} onClick={() => download(r)} />
              {can('document.write') && (r.ownerId === me?.userId || can('document.all')) && (
                <Popconfirm title="Remove this document?" onConfirm={async () => { await api(`/documents/${r.id}`, { method: 'DELETE' }); void qc.invalidateQueries({ queryKey: ['documents'] }); }}>
                  <Button size="small" danger icon={<DeleteOutlined />} />
                </Popconfirm>)}
            </Space>) },
        ]} />
    </>
  );
}
