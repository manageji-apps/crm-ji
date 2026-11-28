import { useState } from 'react';
import { App, Button, InputNumber, Modal, Space, Table, Tabs } from 'antd';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, ApiError, Page, qs, useAuth } from '../api';
import ResourcePage, { RefSelect } from '../components/ResourcePage';
import { money } from '../format';

function PriceBookEntries({ book, onClose }: { book: any; onClose: () => void }) {
  const { message } = App.useApp();
  const qc = useQueryClient();
  const can = useAuth((s) => s.can);
  const [product, setProduct] = useState<string>(), [price, setPrice] = useState<number | null>(null);
  const { data } = useQuery({ queryKey: ['pb-entries', book.id], queryFn: () => api<Page>(`/price-book-entries${qs({ priceBookId: book.id, size: 200 })}`) });
  const reload = () => qc.invalidateQueries({ queryKey: ['pb-entries', book.id] });
  const add = async () => {
    try { await api('/price-book-entries', { body: { priceBookId: book.id, productId: product, unitPrice: price } }); setProduct(undefined); setPrice(null); void reload(); }
    catch (e) { message.error((e as ApiError).message); }
  };
  const del = async (id: string) => { await api(`/price-book-entries/${id}`, { method: 'DELETE' }); void reload(); };
  return (
    <Modal open title={`Prices · ${book.name}`} footer={null} onCancel={onClose} width={640} destroyOnHidden>
      {can('product.write') && (
        <Space style={{ marginBottom: 12 }} wrap>
          <div style={{ width: 260 }}><RefSelect value={product} onChange={setProduct} resource="products" label={(r) => `${r.sku} · ${r.name}`} placeholder="Product" /></div>
          <InputNumber min={0} placeholder="Price" value={price} onChange={setPrice} />
          <Button type="primary" disabled={!product || price == null} onClick={add}>Add price</Button>
        </Space>
      )}
      <Table size="small" rowKey="id" pagination={false} dataSource={data?.items}
        columns={[{ title: 'SKU', dataIndex: 'sku' }, { title: 'Product', dataIndex: 'productName' }, { title: 'Price', dataIndex: 'unitPrice', align: 'right', render: (v) => money(v, book.currency) },
          ...(can('product.write') ? [{ title: '', render: (_: any, r: any) => <Button size="small" danger type="link" onClick={() => del(r.id)}>Remove</Button> }] : [])]} />
    </Modal>
  );
}

export default function Catalog() {
  const [book, setBook] = useState<any>(null);
  return (
    <>
      <div className="page-head"><h2>Products</h2></div>
      <Tabs items={[
        { key: 'p', label: 'Products', children: (
          <ResourcePage resource="products" title="Products" perm="product" defaultSort="name"
            fields={[{ name: 'sku', label: 'SKU', type: 'text', required: true }, { name: 'name', label: 'Name', type: 'text', required: true },
              { name: 'unitPrice', label: 'List price', type: 'number', required: true }, { name: 'currency', label: 'Currency', type: 'text' },
              { name: 'taxRate', label: 'Tax %', type: 'number' }, { name: 'unit', label: 'Unit', type: 'text' }, { name: 'active', label: 'Active', type: 'switch' },
              { name: 'description', label: 'Description', type: 'textarea' }]}
            columns={[{ key: 'sku', title: 'SKU', sorter: true }, { key: 'name', title: 'Name', sorter: true }, { key: 'unitPrice', title: 'List price', render: (v, r) => money(v, r.currency) },
              { key: 'taxRate', title: 'Tax', render: (v) => `${Number(v)}%` }, { key: 'active', title: 'Active', render: (v) => (v ? 'Yes' : 'No') }]} />) },
        { key: 'b', label: 'Price books', children: (
          <ResourcePage resource="price-books" title="Price books" perm="product" defaultSort="name"
            rowActions={(r) => <Button size="small" onClick={() => setBook(r)}>Prices</Button>}
            fields={[{ name: 'name', label: 'Name', type: 'text', required: true }, { name: 'currency', label: 'Currency', type: 'text' },
              { name: 'active', label: 'Active', type: 'switch' }, { name: 'description', label: 'Description', type: 'textarea' }]}
            columns={[{ key: 'name', title: 'Name' }, { key: 'currency', title: 'Currency' }, { key: 'entryCount', title: 'Prices' }, { key: 'active', title: 'Active', render: (v) => (v ? 'Yes' : 'No') }]} />) },
      ]} />
      {book && <PriceBookEntries book={book} onClose={() => setBook(null)} />}
    </>
  );
}
