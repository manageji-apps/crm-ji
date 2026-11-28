import { App, Button, Checkbox } from 'antd';
import { CheckOutlined } from '@ant-design/icons';
import dayjs from 'dayjs';
import { api } from '../api';
import ResourcePage, { FieldDef } from '../components/ResourcePage';
import { dt, opts, tag } from '../format';

const addr: FieldDef[] = [
  { name: 'addressLine1', label: 'Address', type: 'text' }, { name: 'city', label: 'City', type: 'text' },
  { name: 'state', label: 'State', type: 'text' }, { name: 'postalCode', label: 'Postal code', type: 'text' }, { name: 'country', label: 'Country', type: 'text' },
];
const accountRef = (): FieldDef['ref'] => ({ resource: 'accounts', label: (r) => r.name });

export function Accounts() {
  return (
    <ResourcePage resource="accounts" title="Accounts" perm="account" defaultSort="name"
      filters={[{ name: 'type', label: 'Type', type: 'select', options: opts('PROSPECT', 'CUSTOMER', 'PARTNER', 'OTHER') }, { name: 'status', label: 'Status', type: 'select', options: opts('ACTIVE', 'INACTIVE') }]}
      fields={[
        { name: 'name', label: 'Name', type: 'text', required: true }, { name: 'type', label: 'Type', type: 'select', options: opts('PROSPECT', 'CUSTOMER', 'PARTNER', 'OTHER') },
        { name: 'industry', label: 'Industry', type: 'text' }, { name: 'website', label: 'Website', type: 'text' }, { name: 'phone', label: 'Phone', type: 'text' },
        { name: 'email', label: 'E-mail', type: 'text' }, { name: 'employees', label: 'Employees', type: 'number' }, { name: 'annualRevenue', label: 'Annual revenue', type: 'number' },
        { name: 'parentAccountId', label: 'Parent account', type: 'ref', ref: { resource: 'accounts', label: (r) => r.name } },
        { name: 'ownerId', label: 'Owner', type: 'owner' }, ...addr, { name: 'tags', label: 'Tags', type: 'tags' }, { name: 'notes', label: 'Notes', type: 'textarea' },
      ]}
      columns={[
        { key: 'name', title: 'Name', sorter: true }, { key: 'type', title: 'Type', render: tag }, { key: 'industry', title: 'Industry' }, { key: 'city', title: 'City' },
        { key: 'phone', title: 'Phone' }, { key: 'ownerName', title: 'Owner' }, { key: 'lastActivityAt', title: 'Last activity', render: dt },
      ]} />
  );
}

export function Contacts() {
  return (
    <ResourcePage resource="contacts" title="Contacts" perm="contact" defaultSort="lastName"
      fields={[
        { name: 'firstName', label: 'First name', type: 'text' }, { name: 'lastName', label: 'Last name', type: 'text', required: true },
        { name: 'email', label: 'E-mail', type: 'text' }, { name: 'phone', label: 'Phone', type: 'text' }, { name: 'mobile', label: 'Mobile', type: 'text' },
        { name: 'jobTitle', label: 'Job title', type: 'text' },
        { name: 'accountId', label: 'Account', type: 'ref', ref: { ...accountRef()!, initial: (r) => r?.accountName } },
        { name: 'ownerId', label: 'Owner', type: 'owner' }, { name: 'consentEmail', label: 'E-mail consent', type: 'switch' },
        { name: 'consentPhone', label: 'Phone consent', type: 'switch' }, { name: 'optOut', label: 'Opted out of communication', type: 'switch' },
        ...addr, { name: 'tags', label: 'Tags', type: 'tags' }, { name: 'notes', label: 'Notes', type: 'textarea' },
      ]}
      columns={[
        { key: 'lastName', title: 'Name', sorter: true, render: (_, r) => `${r.firstName ?? ''} ${r.lastName}`.trim() }, { key: 'accountName', title: 'Account' },
        { key: 'jobTitle', title: 'Title' }, { key: 'email', title: 'E-mail' }, { key: 'phone', title: 'Phone' },
        { key: 'optOut', title: 'Opt-out', render: (v) => (v ? tag('DENIED') : null) },
      ]} />
  );
}

export function Tasks() {
  const { message } = App.useApp();
  return (
    <ResourcePage resource="tasks" title="Tasks" perm="activity" defaultSort="dueAt" noDelete={false}
      rowClass={(r) => (r.status === 'OPEN' && r.dueAt && dayjs(r.dueAt).isBefore(dayjs()) ? 'row-overdue' : '')}
      filters={[{ name: 'status', label: 'Status', type: 'select', options: opts('OPEN', 'COMPLETED', 'CANCELLED') }, { name: 'priority', label: 'Priority', type: 'select', options: opts('LOW', 'NORMAL', 'HIGH', 'URGENT') },
        { name: 'overdue', label: 'Overdue only', type: 'select', options: [{ value: 'true', label: 'Overdue' }] }, { name: 'dueToday', label: 'Due today', type: 'select', options: [{ value: 'true', label: 'Due today' }] }]}
      rowActions={(r, reload) => r.status === 'OPEN' && (
        <Button size="small" type="primary" ghost icon={<CheckOutlined />} title="Complete"
          onClick={async () => { try { await api(`/tasks/${r.id}/complete`, { body: {} }); message.success('Task completed'); reload(); } catch (e) { message.error((e as Error).message); } }} />)}
      fields={[
        { name: 'subject', label: 'Subject', type: 'text', required: true, wide: true }, { name: 'dueAt', label: 'Due', type: 'datetime' },
        { name: 'priority', label: 'Priority', type: 'select', options: opts('LOW', 'NORMAL', 'HIGH', 'URGENT') }, { name: 'ownerId', label: 'Assign to', type: 'owner' },
        { name: 'status', label: 'Status', type: 'select', options: opts('OPEN', 'COMPLETED', 'CANCELLED'), hideOnCreate: true },
        { name: 'accountId', label: 'Account', type: 'ref', ref: { ...accountRef()!, initial: (r) => r?.accountName } },
        { name: 'description', label: 'Description', type: 'textarea' },
      ]}
      columns={[
        { key: 'subject', title: 'Task', sorter: true }, { key: 'dueAt', title: 'Due', sorter: true, render: dt }, { key: 'priority', title: 'Priority', render: tag },
        { key: 'status', title: 'Status', render: tag }, { key: 'ownerName', title: 'Owner' },
      ]} />
  );
}
export { Checkbox };
