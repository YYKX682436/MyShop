type NativeFiles = {
  version: number
  maxBytes: number
  transfer: (blob: Blob, filename: string, action: "save" | "share", signal?: AbortSignal) => Promise<unknown>
}

declare global {
  interface Window { aikayunFiles?: NativeFiles }
}

/** Only lack of a native capability falls back. An accepted failure must never save twice. */
export async function saveFile(blob: Blob, filename: string, signal?: AbortSignal): Promise<void> {
  const native = typeof window === "undefined" ? undefined : window.aikayunFiles
  if (native?.version === 1 && typeof native.transfer === "function") {
    await native.transfer(blob, filename, "save", signal)
    return
  }
  if (signal?.aborted) throw new DOMException("文件操作已取消", "AbortError")
  const url = URL.createObjectURL(blob)
  const anchor = document.createElement("a")
  anchor.href = url
  anchor.download = filename
  document.body.append(anchor)
  anchor.click()
  anchor.remove()
  // Allow the browser to consume the URL before releasing it.
  window.setTimeout(() => URL.revokeObjectURL(url), 30_000)
}

export function attachmentFilename(disposition: string | null, fallback: string): string {
  let name = disposition?.match(/filename\*\s*=\s*UTF-8''([^;]+)/i)?.[1]
  if (name) { try { name = decodeURIComponent(name.trim()) } catch { name = undefined } }
  if (!name) name = disposition?.match(/filename\s*=\s*"([^"\r\n]*)"|filename\s*=\s*([^;\r\n]*)/i)?.slice(1).find(Boolean)
  return (name || fallback).replace(/[\u0000-\u001f\u007f/\\:*?"<>|]/g, "_").trim().replace(/^\.+|\.+$/g, "").slice(0, 160) || fallback
}
