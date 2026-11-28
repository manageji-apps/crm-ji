import { ReactNode, useEffect, useMemo, useState } from 'react';
import { App, Button, DatePicker, Form, Input, InputNumber, Modal, Popconfirm, Select, Space, Switch, Table } from 'antd';
import { DeleteOutlined, EditOutlined, PlusOutlined, ReloadOutlined } from '@ant-design/icons';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import dayjs from 'dayjs';
import { api, ApiError, Page, qs, useAuth } from '../api';

export type FieldType = 'text' | 'textarea' | 'number' | 'date' | 'datetime' | 'select' | 'switch' | 'tags' | 'owner' | 'ref' | 'json';
export interface FieldDef {
  name: string; label: string; type: FieldType; required?: boolean; options?: { value: string; label: string }[];
  ref?: { resource: string; label: (r: any) => string; initial?: (row: any) => string | undefined };
  createOnly?: boolean; hideOnCreate?: boolean; help?: string; wide?: boolean; max?: number;
}
export interface ColDef { key: string; title: string; render?: (v: any, row: any) => ReactNode; sorter?: boolean; width?: number }

interface Props {
  resource: string; title: string; perm: string; columns: ColDef[]; fields: FieldDef[]; filters?: FieldDef[];
  rowActions?: (row: any, reload: () => void) => ReactNode; toolbar?: ReactNode; fixedQuery?: Record<string, unknown>;
  onRowOpen?: (row: any) => void; rowClass?: (row: any) => string; defaultSort?: string; createDefaults?: Record<string, unknown>;
  noDelete?: boolean; noEdit?: boolean; noCreate?: boolean;
  /** Permissions that gate the edit / delete buttons when they differ from `<perm>.write` / `<perm>.delete`. */
  writePerm?: string; deletePerm?: string;
}

function toForm(fields: FieldDef[], row: any) {
  const v: Record<string, any> = {};
  for (const f of fields) {
    const x = row?.[f.name];
    if (x === undefined || x === null) continue;
    v[f.name] = f.type === 'date' || f.type === 'datetime' ? dayjs(x) : f.type === 'json' ? JSON.stringify(x) : x;
  }
  return v;
}
function toBody(fields: FieldDef[], v: Record<string, any>, editing: boolean, row?: any) {
  const b: Record<string, unknown> = {};
  for (const f of fields) {
    if (editing && f.createOnly) continue;
    let x = v[f.name];
    if (x === undefined) { if (editing && f.type !== 'owner' && row?.[f.name] != null) x = null; else continue; }
    if (dayjs.isDayjs(x)) x = f.type === 'date' ? x.format('YYYY-MM-DD') : x.toISOString();
    if (f.type === 'json' && typeof x === 'string' && x.trim()) { try { x = JSON.parse(x); } catch { throw new Error(`${f.label}: not valid JSON`); } }
    if (x === '' ) x = null;
    if (x === null && !editing) continue;
    b[f.name] = x;
  }
  return b;
}

export function RefSelect({ value, onChange, resource, label, initial, placeholder }: {
  value?: string; onChange?: (v?: string) => void; resource: string; label: (r: any) => string; initial?: string; placeholder?: string;
}) {
  const [q, setQ] = useState('');
  const { data } = useQuery({ queryKey: ['ref', resource, q], queryFn: () => api<Page>(`/${resource}${qs({ q, size: 20 })}`) });
  const options = useMemo(() => {
    const o = (data?.items ?? []).map((r) => ({ value: r.id as string, label: label(r) }));
    if (value && initial && !o.some((x) => x.value === value)) o.unshift({ value, label: initial });
    return o;
  }, [data, value, initial]);
  return <Select showSearch allowClear filterOption={false} onSearch={setQ} value={value} onChange={(v) => onChange?.(v)} options={options} placeholder={placeholder ?? 'Search…'} />;
}

export function useUsers() {
  const can = useAuth((s) => s.can);
  return useQuery({ queryKey: ['users-lite'], enabled: can('user.read'), queryFn: () => api<Page>('/users?size=200&status=ACTIVE') });
}

function Input_(f: FieldDef, row: any, users: any[]) {
  switch (f.type) {
    case 'json':
    case 'textarea': return <Input.TextArea rows={3} maxLength={f.max} />;
    case 'number': return <InputNumber style={{ width: '100%' }} min={0} />;
    case 'date': return <DatePicker style={{ width: '100%' }} />;
    case 'datetime': return <DatePicker showTime style={{ width: '100%' }} />;
    case 'switch': return <Switch />;
    case 'tags': return <Select mode="tags" tokenSeparators={[',']} />;
    case 'select': return <Select allowClear={!f.required} options={f.options} />;
    case 'owner': return <Select allowClear showSearch optionFilterProp="label" options={users.map((u) => ({ value: u.id, label: u.fullName }))} />;
    case 'ref': return <RefSelect resource={f.ref!.resource} label={f.ref!.label} initial={f.ref!.initial?.(row)} />;
    default: return <Input maxLength={f.max} />;
  }
}

export function RecordForm({ open, title, fields, row, onClose, onSubmit, saving, perm }: {
  open: boolean; title: string; fields: FieldDef[]; row?: any; onClose: () => void; saving: boolean; perm: string;
  onSubmit: (values: Record<string, any>, setErrors: (e: { field: string; message: string }[]) => void) => void;
}) {
  const [form] = Form.useForm();
  const can = useAuth((s) => s.can);
  const users = useUsers().data?.items ?? [];
  const editing = !!row;
  useEffect(() => { if (open) { form.resetFields(); form.setFieldsValue(toForm(fields, row)); } }, [open, row]);
  const visible = fields.filter((f) => !(editing && f.createOnly) && !(!editing && f.hideOnCreate) && (f.type !== 'owner' || (can(`${perm}.all`) && users.length > 0)));
  return (
    <Modal open={open} title={title} onCancel={onClose} okText="Save" confirmLoading={saving} width={680} destroyOnHidden onOk={() => form.submit()}>
      <Form form={form} layout="vertical" onFinish={(v) => onSubmit(v, (errs) => form.setFields(errs.map((e) => ({ name: e.field, errors: [e.message] }))))}>
        <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '0 16px' }}>
          {visible.map((f) => (
            <Form.Item key={f.name} name={f.name} label={f.label} extra={f.help} valuePropName={f.type === 'switch' ? 'checked' : 'value'}
              rules={f.required ? [{ required: true, message: `${f.label} is required` }] : []}
              style={{ gridColumn: f.wide || f.type === 'textarea' ? 'span 2' : undefined }}>
              {Input_(f, row, users)}
            </Form.Item>
          ))}
        </div>
      </Form>
    </Modal>
  );
}

export default function ResourcePage(p: Props) {
  const { message } = App.useApp();
  const qc = useQueryClient();
  const can = useAuth((s) => s.can);
  const [page, setPage] = useState(0), [size, setSize] = useState(25), [q, setQ] = useState(''), [sort, setSort] = useState<string | undefined>(p.defaultSort);
  const [filter, setFilter] = useState<Record<string, unknown>>({});
  const [editing, setEditing] = useState<any | null | undefined>(undefined);   // undefined = closed, null = new
  const users = useUsers().data?.items ?? [];
  const params = { page, size, q, sort, ...p.fixedQuery, ...filter };
  const { data, isFetching, refetch } = useQuery({ queryKey: [p.resource, params], queryFn: () => api<Page>(`/${p.resource}${qs(params)}`) });
  const reload = () => { void qc.invalidateQueries({ queryKey: [p.resource] }); };

  const save = useMutation({
    mutationFn: ({ body, id, version }: { body: Record<string, unknown>; id?: string; version?: number }) =>
      id ? api(`/${p.resource}/${id}`, { method: 'PATCH', body: { ...body, version } }) : api(`/${p.resource}`, { body: { ...p.createDefaults, ...body } }),
  });
  const del = useMutation({ mutationFn: (id: string) => api(`/${p.resource}/${id}`, { method: 'DELETE' }) });

  const cols = [
    ...p.columns.map((c) => ({ title: c.title, dataIndex: c.key, key: c.key, width: c.width, sorter: c.sorter, render: c.render ? (v: any, r: any) => c.render!(v, r) : undefined })),
    {
      title: '', key: 'actions', fixed: 'right' as const, width: 150,
      render: (_: any, r: any) => (
        <Space size="small" onClick={(e) => e.stopPropagation()}>
          {p.rowActions?.(r, reload)}
          {can(p.writePerm ?? `${p.perm}.write`) && !p.noEdit && <Button size="small" icon={<EditOutlined />} onClick={() => setEditing(r)} />}
          {can(p.deletePerm ?? `${p.perm}.delete`) && !p.noDelete && (
            <Popconfirm title="Delete this record?" onConfirm={async () => { try { await del.mutateAsync(r.id); message.success('Deleted'); reload(); } catch (e) { message.error((e as Error).message); } }}>
              <Button size="small" danger icon={<DeleteOutlined />} />
            </Popconfirm>
          )}
        </Space>
      ),
    },
  ];

  return (
    <>
      <div className="page-head">
        <h2>{p.title}</h2>
        <Space wrap>
          {p.toolbar}
          <Input.Search placeholder="Search" allowClear onSearch={(v) => { setQ(v); setPage(0); }} style={{ width: 220 }} />
          {p.filters?.map((f) => (
            <Select key={f.name} allowClear placeholder={f.label} style={{ minWidth: 140 }} options={f.type === 'owner' ? users.map((u: any) => ({ value: u.id, label: u.fullName })) : f.options}
              onChange={(v) => { setFilter((s) => ({ ...s, [f.name]: v })); setPage(0); }} />
          ))}
          <Button icon={<ReloadOutlined />} onClick={() => refetch()} />
          {can(p.writePerm ?? `${p.perm}.write`) && !p.noCreate && <Button type="primary" icon={<PlusOutlined />} onClick={() => setEditing(null)}>New</Button>}
        </Space>
      </div>
      <Table rowKey="id" size="middle" loading={isFetching} dataSource={data?.items} columns={cols} scroll={{ x: 'max-content' }}
        rowClassName={(r) => p.rowClass?.(r) ?? ''} onRow={(r) => ({ onClick: () => p.onRowOpen?.(r), style: p.onRowOpen ? { cursor: 'pointer' } : undefined })}
        pagination={{ current: page + 1, pageSize: size, total: data?.total, showSizeChanger: true, showTotal: (t) => `${t} records`, onChange: (pg, sz) => { setPage(pg - 1); setSize(sz); } }}
        onChange={(_, __, s: any) => { setSort(s?.order ? `${s.order === 'descend' ? '-' : ''}${s.field}` : p.defaultSort); }} />
      <RecordForm open={editing !== undefined} perm={p.perm} title={editing ? `Edit ${p.title.toLowerCase()}` : `New ${p.title.toLowerCase()}`} fields={p.fields} row={editing ?? undefined}
        saving={save.isPending} onClose={() => setEditing(undefined)}
        onSubmit={async (values, setErrors) => {
          try {
            await save.mutateAsync({ body: toBody(p.fields, values, !!editing, editing), id: editing?.id, version: editing?.version });
            message.success('Saved'); setEditing(undefined); reload();
          } catch (e) {
            const err = e as ApiError;
            if (err.details?.length) setErrors(err.details);
            message.error(err.code === 'VERSION_CONFLICT' ? 'Someone else changed this record. Reload and try again.' : err.message);
            if (err.code === 'VERSION_CONFLICT') reload();
          }
        }} />
    </>
  );
}
