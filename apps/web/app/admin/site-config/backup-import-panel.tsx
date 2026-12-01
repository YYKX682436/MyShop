"use client"

import { useEffect, useRef, useState } from "react"
import { useRouter } from "next/navigation"
import { Button } from "@/components/ui/button"
import { Input } from "@/components/ui/input"
import { useAuth, useLocale } from "@/lib/context"
import { validArchive, canRestore, restoreFinished, uploadChunks, type RestoreState } from "@/lib/backup-import"
import { adminRestoreApi, ApiError, isUnauthorizedApiError } from "@/services/api"

export function BackupImportPanel({ userId, exportBusy, onBusyChange }: {
  userId: string
  exportBusy: boolean
  onBusyChange: (busy: boolean) => void
}) {
  const { locale } = useLocale()
  const router = useRouter()
  const { logout } = useAuth()
  const label = (cn: string, en: string) => locale === "zh" ? cn : en
  const [file, setFile] = useState<File | null>(null)
  const [password, setPassword] = useState("")
  const [confirmed, setConfirmed] = useState(false)
  const [uploading, setUploading] = useState(false)
  const [received, setReceived] = useState(0)
  const [ticket, setTicket] = useState("")
  const [state, setState] = useState<RestoreState | null>(null)
  const [error, setError] = useState("")
  const upload = useRef<AbortController | null>(null)
  const storageKey = `myshop.restore.${userId}`
  useEffect(() => {
    try { setTicket(sessionStorage.getItem(storageKey) || "") } catch { /* storage can be disabled */ }
    return () => upload.current?.abort()
  }, [storageKey])

  useEffect(() => {
    if (!ticket) return
    const controller = new AbortController()
    let timer: ReturnType<typeof setTimeout>
    async function poll() {
      try {
        const next = await adminRestoreApi.status(ticket, controller.signal)
        if (controller.signal.aborted) return
        setState(next)
        setError("")
        if (restoreFinished(next) || next.phase === "uploading") {
          if (next.phase === "uploading") {
            await adminRestoreApi.cancel(ticket)
            setError(locale === "zh" ? "还原未启动，请重试" : "Restore did not start. Please retry.")
          }
          try { sessionStorage.removeItem(storageKey) } catch { /* optional */ }
          setTicket("")
          return
        }
      } catch (failure) {
        if (controller.signal.aborted) return
        setError(failure instanceof Error ? failure.message : String(failure))
        if (failure instanceof ApiError && [400, 401, 403, 404].includes(failure.status)) {
          try { sessionStorage.removeItem(storageKey) } catch { /* optional */ }
          setTicket("")
          return
        }
      }
      if (!controller.signal.aborted) timer = setTimeout(poll, 1500)
    }
    void poll()
    return () => { controller.abort(); clearTimeout(timer) }
  }, [ticket, storageKey, locale])

  async function start() {
    if (!file || !canRestore(file, password, confirmed) || upload.current || ticket) return
    const controller = new AbortController()
    upload.current = controller
    setUploading(true); setReceived(0); setState(null); setError("")
    let id = "", dispatched = false
    try {
      const session = await adminRestoreApi.open(file.size)
      id = session.id
      controller.signal.throwIfAborted()
      await uploadChunks(file, session.chunk_size,
        (offset, chunk) => adminRestoreApi.chunk(id, offset, chunk, controller.signal), setReceived)
      controller.signal.throwIfAborted()
      setPassword(""); setConfirmed(false)
      dispatched = true
      try { sessionStorage.setItem(storageKey, id) } catch { /* optional */ }
      try { setState(await adminRestoreApi.execute(id, password)) }
      finally { setTicket(id) } // A lost acknowledgement must never submit a second restore.
    } catch (failure) {
      if (id && !dispatched) await adminRestoreApi.cancel(id).catch(() => {})
      if (!controller.signal.aborted) setError(failure instanceof Error ? failure.message : String(failure))
    } finally {
      upload.current = null
      setUploading(false)
    }
  }

  const complete = state?.phase === "complete"
  const busy = uploading || !!ticket || complete
  useEffect(() => {
    onBusyChange(Boolean(busy))
    return () => onBusyChange(false)
  }, [busy, onBusyChange])
  return <section className="space-y-3 border-t pt-4">
    <h3 className="font-medium">{label("导入还原", "Restore from backup")}</h3>
    <fieldset disabled={busy || exportBusy} className="grid gap-3 text-sm sm:grid-cols-2">
      <label>{label("加密备份文件", "Encrypted backup file")}<Input type="file" accept=".tar.gz.enc"
        onChange={event => {
          const selected = event.target.files?.[0] ?? null
          setFile(selected)
          setError(selected && !validArchive(selected)
            ? label("请选择有效的 .tar.gz.enc 文件，最大 8 GiB", "Select a .tar.gz.enc file up to 8 GiB.") : "")
        }} /></label>
      <label>{label("文件解密密码", "Backup file password")}<Input type="password" autoComplete="off" maxLength={256}
        value={password} onChange={event => setPassword(event.target.value)} /></label>
      <label className="flex items-start gap-2 sm:col-span-2"><input type="checkbox" className="mt-1" checked={confirmed}
        onChange={event => setConfirmed(event.target.checked)} />
        {label("确认覆盖当前商城全部数据。还原期间将暂停访问，完成后需重新登录。",
          "Replace all store data. Access will pause during restore. Sign in again afterward.")}</label>
      <div><Button variant="destructive" disabled={!canRestore(file, password, confirmed)} onClick={() => void start()}>
        {label("开始还原", "Start restore")}</Button></div>
    </fieldset>
    {uploading && file && <div className="flex items-center gap-3 text-sm">
      <progress aria-label={label("已上传", "Uploaded")} value={received} max={file.size} />
      <span>{Math.floor(100 * received / file.size)}% · {received.toLocaleString()} B</span>
      <Button size="sm" variant="ghost" onClick={() => upload.current?.abort()}>{label("取消上传", "Cancel upload")}</Button>
    </div>}
    <p role="status" className="text-sm">{state?.phase === "checking" ? label("正在校验备份", "Checking backup")
      : state?.phase === "restoring" ? label("正在还原，商城维护中", "Restoring. Store access is paused.")
      : complete ? label("还原完成", "Restore complete") : null}</p>
    {complete && <Button onClick={async () => {
      try { await logout() }
      catch (failure) {
        if (!isUnauthorizedApiError(failure)) {
          setError(failure instanceof Error ? failure.message : String(failure))
          return
        }
      }
      router.replace("/login")
    }}>
      {label("重新登录", "Sign in again")}</Button>}
    {(error || state?.message) && <p role="alert" className="text-sm text-destructive">{error || state?.message}</p>}
  </section>
}
