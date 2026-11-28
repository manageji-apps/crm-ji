import { useEffect, useRef, useState } from 'react';
import { App, Button, Checkbox, Input, Modal, Space } from 'antd';
import { api } from '../api';

/** Freehand signature canvas that reports a PNG data URL (or undefined when blank). */
export function SignaturePad({ onChange }: { onChange: (png?: string) => void }) {
  const ref = useRef<HTMLCanvasElement>(null);
  const drawing = useRef(false);
  const pos = (e: React.PointerEvent) => { const r = ref.current!.getBoundingClientRect(); return { x: ((e.clientX - r.left) / r.width) * 400, y: ((e.clientY - r.top) / r.height) * 120 }; };
  useEffect(() => { const c = ref.current!.getContext('2d')!; c.lineWidth = 2; c.lineCap = 'round'; c.strokeStyle = '#191919'; }, []);
  return (
    <div>
      <canvas ref={ref} width={400} height={120} aria-label="signature pad" style={{ border: '1px dashed #aaa', borderRadius: 6, width: '100%', maxWidth: 400, touchAction: 'none', background: '#fff' }}
        onPointerDown={(e) => { drawing.current = true; const c = ref.current!.getContext('2d')!; const p = pos(e); c.beginPath(); c.moveTo(p.x, p.y); ref.current!.setPointerCapture(e.pointerId); }}
        onPointerMove={(e) => { if (!drawing.current) return; const c = ref.current!.getContext('2d')!; const p = pos(e); c.lineTo(p.x, p.y); c.stroke(); }}
        onPointerUp={() => { drawing.current = false; onChange(ref.current!.toDataURL('image/png')); }} />
      <Button size="small" onClick={() => { ref.current!.getContext('2d')!.clearRect(0, 0, 400, 120); onChange(undefined); }}>Clear</Button>
    </div>
  );
}

/** Dialog collecting a typed name, an optional drawn signature and the agreement tick. Posts to `path` and calls onDone with the response. */
export function SignDialog({ open, title, path, nameField = 'signedBy', needAgree, onClose, onDone, extra }: {
  open: boolean; title: string; path: string; nameField?: string; needAgree?: boolean; onClose: () => void; onDone: (r: any) => void; extra?: Record<string, unknown>;
}) {
  const { message } = App.useApp();
  const [name, setName] = useState(''), [agree, setAgree] = useState(false), [img, setImg] = useState<string | undefined>();
  return (
    <Modal open={open} title={title} onCancel={onClose} okText="Sign" okButtonProps={{ disabled: name.trim().length < 2 || (needAgree && !agree) }}
      onOk={async () => {
        try { onDone(await api(path, { body: { ...extra, [nameField]: name.trim(), agree, signatureImage: img } })); setName(''); setAgree(false); setImg(undefined); }
        catch (e) { message.error((e as Error).message); }
      }}>
      <Space direction="vertical" style={{ width: '100%' }}>
        <Input aria-label="signedBy" placeholder="Type your full name" value={name} onChange={(e) => setName(e.target.value)} />
        <SignaturePad onChange={setImg} />
        <Checkbox checked={agree} onChange={(e) => setAgree(e.target.checked)}>I have read and agree to this document</Checkbox>
      </Space>
    </Modal>
  );
}

/** Fetches a protected file with the bearer token and saves it. */
export async function downloadFile(path: string, filename: string, init?: { body?: unknown }) {
  const b = await api<Blob>(path, init?.body !== undefined ? { body: init.body } : {});
  const a = document.createElement('a');
  a.href = URL.createObjectURL(b); a.download = filename; a.click();
  setTimeout(() => URL.revokeObjectURL(a.href), 5000);
}
