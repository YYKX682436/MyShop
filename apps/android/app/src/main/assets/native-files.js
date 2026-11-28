function(documentId, maxBytes, binary) {
  'use strict';
  if (window !== window.top || !window.AikayunFilePort || window.aikayunFiles?.documentId === documentId) return;
  const port = window.AikayunFilePort;
  let active = null;
  port.onmessage = event => {
    if (!active) return;
    try {
      const reply = JSON.parse(event.data);
      if (reply.id && reply.id !== active.id) return;
      const waiter = active.waiter;
      active.waiter = null;
      if (reply.status === 'error' || reply.status === 'cancelled') waiter?.reject(new Error(reply.error || '文件操作已取消'));
      else waiter?.resolve(reply);
    } catch { active.waiter?.reject(new Error('文件回执无效')); }
  };
  const send = payload => new Promise((resolve, reject) => {
    if (!active) { reject(new Error('文件任务已结束')); return; }
    active.waiter = { resolve, reject };
    try { port.postMessage(payload); } catch (error) { active.waiter = null; reject(error); }
  });
  const json = data => JSON.stringify({ ...data, document: documentId, id: active.id });
  async function transfer(blob, name, action = 'save', signal) {
    if (active) throw new Error('请等待当前文件处理完成');
    if (!(blob instanceof Blob) || blob.size > maxBytes) throw new Error('文件超过 32 MiB 上限');
    if (signal?.aborted) throw new Error('文件操作已取消');
    const id = crypto.randomUUID();
    active = { id, waiter: null };
    let timer;
    const cancel = () => {
      if (active?.id !== id) return;
      port.postMessage(json({ type: 'cancel' }));
      active.waiter?.reject(new Error(signal?.aborted ? '文件操作已取消' : '文件交接超时'));
    };
    // Sliding timeout; hidden time during a system share/chooser is not a failed transfer.
    const deadline = () => { clearTimeout(timer); if (document.visibilityState === 'visible') timer = setTimeout(cancel, 120000); };
    const visibility = () => { clearTimeout(timer); deadline(); };
    signal?.addEventListener('abort', cancel, { once: true });
    document.addEventListener('visibilitychange', visibility);
    try {
      deadline();
      const ready = await send(json({ type: 'begin', name, mime: blob.type || 'application/octet-stream', length: blob.size, action }));
      if (ready.status !== 'ready') throw new Error('文件交接未就绪');
      let sequence = 0;
      for (let offset = 0; offset < blob.size; offset += 49152) {
        if (signal?.aborted) throw new Error('文件操作已取消');
        const buffer = await blob.slice(offset, offset + 49152).arrayBuffer();
        let payload;
        if (binary) {
          const bytes = new Uint8Array(buffer.byteLength + 40);
          bytes.set(new TextEncoder().encode(id));
          new DataView(bytes.buffer).setUint32(36, sequence);
          bytes.set(new Uint8Array(buffer), 40); payload = bytes.buffer;
        } else {
          const bytes = new Uint8Array(buffer); let raw = '';
          for (let i = 0; i < bytes.length; i += 4096) raw += String.fromCharCode(...bytes.subarray(i, i + 4096));
          payload = json({ type: 'chunk', sequence, data: btoa(raw) });
        }
        const reply = await send(payload);
        if (reply.status !== 'chunk' || reply.sequence !== sequence + 1) throw new Error('文件块回执无效');
        sequence++; deadline();
      }
      const result = await send(json({ type: 'end', sequence }));
      if (result.status !== 'done') throw new Error('文件未保存');
      return result;
    } catch (error) {
      try { if (active?.id === id) port.postMessage(json({ type: 'cancel' })); } catch {}
      throw error;
    } finally {
      clearTimeout(timer); signal?.removeEventListener('abort', cancel);
      document.removeEventListener('visibilitychange', visibility);
      if (active?.id === id) active = null;
    }
  }
  async function fromUrl(url, action) {
    try {
      const parsed = new URL(url, location.href);
      if (!['blob:', 'data:'].includes(parsed.protocol) || parsed.protocol === 'blob:' && parsed.origin !== location.origin) throw new Error('此图片不可读取，可在浏览器中打开');
      if (parsed.protocol === 'data:' && url.length > maxBytes * 1.4) throw new Error('图片超过 32 MiB');
      const response = await fetch(url);
      if (!response.ok) throw new Error('图片读取失败');
      const blob = await response.blob();
      if (!blob.type.startsWith('image/')) throw new Error('此内容不是图片');
      await transfer(blob, '图片', action);
    } catch (error) { window.alert(error instanceof Error ? error.message : '文件操作失败'); }
  }
  Object.defineProperty(window, 'aikayunFiles', { configurable: true, value: Object.freeze({ version: 1, documentId, maxBytes, transfer, fromUrl }) });
}
