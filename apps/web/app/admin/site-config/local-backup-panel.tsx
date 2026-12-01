"use client"

import { useCallback, useEffect, useId, useRef, useState } from "react"
import { Button } from "@/components/ui/button"
import { Input } from "@/components/ui/input"
import { Switch } from "@/components/ui/switch"
import { SettingsSection } from "@/components/admin/shared"
import { useLocale } from "@/lib/context"
import { backupDirectory, canExport, writeBackup, type BackupDirectory, type BackupStatus, type DirectoryPicker } from "@/lib/local-backup"
import { adminBackupApi } from "@/services/api"

import { BackupImportPanel } from "./backup-import-panel"

type PickerWindow = Window & { showDirectoryPicker?: DirectoryPicker }

export function LocalBackupPanel({ userId }: { userId: string }) {
  const { locale } = useLocale()
  const label = (zh: string, en: string) => locale === "zh" ? zh : en
  const [config, setConfig] = useState<BackupStatus | null>(null)
  const [busy, setBusy] = useState(false)
  const [importBusy, setImportBusy] = useState(false)
  const [editing, setEditing] = useState(false)
  const [password, setPassword] = useState("")
  const [confirmation, setConfirmation] = useState("")
  const [directory, setDirectory] = useState<BackupDirectory | null>(null)
  const [authorized, setAuthorized] = useState(false)
  const [confirmed, setConfirmed] = useState(false)
  const [media, setMedia] = useState(true)
  const [message, setMessage] = useState("")
  const [error, setError] = useState("")
  const [bytes, setBytes] = useState<number | null>(null)
  const active = useRef<AbortController | null>(null)
  const guide = useRef<HTMLDialogElement>(null)
  const titleId = useId()
  const picker = typeof window !== "undefined" && typeof (window as PickerWindow).showDirectoryPicker === "function"
  const unlocked = Boolean(config?.enabled && config.backup_password_configured)
  const destinationReady = picker ? authorized && !!directory : confirmed
  const ready = canExport(config, destinationReady, busy || importBusy || editing)

  const load = useCallback(async () => {
    setError("")
    try { setConfig(await adminBackupApi.status()) }
    catch (failure) { setError(String(failure instanceof Error ? failure.message : failure)) }
  }, [])
  useEffect(() => {
    void load()
    return () => active.current?.abort()
  }, [load])
  useEffect(() => {
    let current = true
    if (picker) void backupDirectory(userId).then(async handle => {
      if (!handle) return
      const allowed = await handle.queryPermission({ mode: "readwrite" }) === "granted"
      if (current) { setDirectory(handle); setAuthorized(allowed) }
    }).catch(() => {})
    return () => { current = false }
  }, [picker, userId])

  async function run(action: () => Promise<void>) {
    setBusy(true)
    setError("")
    setMessage("")
    try { await action() }
    catch (failure) {
      if (!(failure instanceof DOMException && failure.name === "AbortError")) {
        setError(String(failure instanceof Error ? failure.message : failure))
      }
    } finally { setBusy(false) }
  }

  async function pick() {
    const chosen = await (window as PickerWindow).showDirectoryPicker!({ id: "myshop-backup", mode: "readwrite" })
    setDirectory(chosen)
    setAuthorized(await chosen.queryPermission({ mode: "readwrite" }) === "granted")
    await backupDirectory(userId, chosen).catch(() => {})
  }

  async function download() {
    if (!directory || !ready) return
    const controller = new AbortController()
    active.current = controller
    try {
      if (await directory.requestPermission({ mode: "readwrite" }) !== "granted") {
        setAuthorized(false)
        return
      }
      controller.signal.throwIfAborted()
      setBytes(0)
      const response = await fetch(adminBackupApi.exportUrl(media), { credentials: "include", cache: "no-store", signal: controller.signal })
      const name = await writeBackup(response, directory, controller.signal, setBytes)
      setMessage(label("已保存", "Saved") + " · " + directory.name + "/" + name)
    } catch (failure) {
      if (failure instanceof DOMException && failure.name === "NotAllowedError") setAuthorized(false)
      throw failure
    } finally {
      controller.abort()
      active.current = null
      setBytes(null)
    }
  }

  function clearPassword() { setPassword(""); setConfirmation(""); setEditing(false) }

  return <SettingsSection title={<span className="flex items-center justify-between gap-4">
    {label("数据备份", "Data backup")}
    <Button variant="ghost" size="sm" onClick={() => guide.current?.showModal()}>{label("还原指南", "Restore guide")}</Button>
  </span>}>
    <dialog ref={guide} aria-labelledby={titleId} className="m-auto max-h-[85dvh] w-[min(36rem,90vw)] overscroll-contain rounded-surface bg-surface p-5 text-foreground shadow-xl backdrop:overflow-hidden backdrop:overscroll-contain backdrop:bg-overlay/55">
      <h2 id={titleId} className="text-lg font-semibold">{label("灾备还原", "Disaster recovery")}</h2>
      <p className="my-3 text-sm">{label("在新服务器的私有空目录执行，设置 BACKUP 为备份文件路径、PGDATABASE 为目标空数据库。", "Use a private empty directory on the new server. Set BACKUP to the backup file and PGDATABASE to an empty database.")}</p>
      <pre className="overflow-x-auto rounded-control bg-muted p-3 text-xs">{`set -eu
umask 077
openssl enc -d -aes-256-cbc -pbkdf2 -iter 100000 -md sha256 \\
  -in "$BACKUP" -out backup.tar.gz
gzip -t backup.tar.gz && tar -xzf backup.tar.gz
pg_restore --exit-on-error --single-transaction --no-owner \\
  --no-privileges -d "$PGDATABASE" database.dump`}</pre>
      <p className="my-3 text-sm">{label("按 manifest.json 恢复媒体挂载目录，所有者设为 10001:10001。启动 API 前恢复原 .env 和 SUPPLIER_MASTER_KEY。", "Restore media mounts according to manifest.json with owner 10001:10001. Restore the original .env and SUPPLIER_MASTER_KEY before starting the API.")}</p>
      <pre className="mb-3 overflow-x-auto rounded-control bg-muted p-3 text-xs">{`# include_media=true
sudo rsync -a --chown=10001:10001 --chmod=D750,F640 \\
  uploads/ "\${UPLOAD_HOST_PATH:?}/"
sudo rsync -a --chown=10001:10001 --chmod=D750,F640 \\
  private-uploads/ "\${PRIVATE_UPLOAD_HOST_PATH:?}/"`}</pre>
      <form method="dialog"><Button type="submit">{label("关闭", "Close")}</Button></form>
    </dialog>
    <div className="max-w-2xl space-y-5">
      <label className="flex items-center justify-between gap-4 text-sm font-medium">{label("备份总开关", "Enable backups")}
        <Switch checked={config?.enabled ?? false} disabled={!config || busy || importBusy} aria-label={label("备份总开关", "Enable backups")}
          onCheckedChange={enabled => void run(async () => { setConfig(await adminBackupApi.toggle(enabled)); clearPassword() })} />
      </label>
      {config && <fieldset disabled={!config.enabled || busy || importBusy} className="space-y-2 border-t pt-4">
        {config.backup_password_configured && !editing
          ? <div className="flex items-center justify-between gap-3 text-sm">{label("已配置备份密码", "Backup password configured")}
            <Button size="sm" variant="outline" onClick={() => setEditing(true)}>{label("修改密码", "Change password")}</Button></div>
          : <form className="grid gap-3 sm:grid-cols-2" onSubmit={event => {
            event.preventDefault()
            if (password !== confirmation) { setError(label("两次输入的密码不一致", "Passwords do not match")); return }
            void run(async () => { setConfig(await adminBackupApi.password(password)); clearPassword() })
          }}>
            <label className="space-y-1 text-sm">{label("备份加密密码", "Backup password")}<Input type="password" autoComplete="new-password" required minLength={8} maxLength={256} value={password} onChange={e => setPassword(e.target.value)} /></label>
            <label className="space-y-1 text-sm">{label("确认密码", "Confirm password")}<Input type="password" autoComplete="new-password" required value={confirmation} onChange={e => setConfirmation(e.target.value)} /></label>
            <div className="flex gap-2 sm:col-span-2"><Button type="submit" size="sm">{label("保存密码", "Save password")}</Button>
              {editing && <Button type="button" variant="ghost" size="sm" onClick={clearPassword}>{label("取消", "Cancel")}</Button>}</div>
          </form>}
      </fieldset>}
      <fieldset disabled={!unlocked || busy || importBusy || editing} className="space-y-4 border-t pt-4 text-sm disabled:opacity-60">
        <div className="space-y-2">
          <h3 className="font-medium">{label("本地保存位置", "Local destination")}</h3>
          {picker ? <div className="flex flex-wrap items-center gap-2">
            {directory && <span className="break-all">{directory.name}</span>}
            {directory && !authorized && <Button size="sm" variant="outline" onClick={() => void run(async () => {
              setAuthorized(await directory.requestPermission({ mode: "readwrite" }) === "granted")
            })}>{label("重新授权", "Grant access")}</Button>}
            <Button size="sm" variant="outline" onClick={() => void run(pick)}>{label("选择备份目录", "Choose backup folder")}</Button>
          </div> : <>
            <p className="text-muted-foreground">{label("当前浏览器不支持指定目录，将使用系统下载位置。", "This browser uses the system download location.")}</p>
            <label className="flex items-center gap-2"><input type="checkbox" checked={confirmed} onChange={e => setConfirmed(e.target.checked)} />{label("确认使用默认下载目录", "Use the default download folder")}</label>
          </>}
        </div>
        <label className="flex items-center gap-2"><input type="checkbox" disabled={!destinationReady} checked={media} onChange={e => setMedia(e.target.checked)} />{label("包含媒体与私有附件", "Include media and private attachments")}</label>
      </fieldset>
      <div className="flex flex-wrap items-center gap-3">
        {!picker && ready ? <Button asChild>
          <a href={adminBackupApi.exportUrl(media)} download onClick={() => {
            setError("")
            setMessage(label("已请求下载，请在浏览器下载列表查看进度。", "Download requested. Check your browser’s downloads for progress."))
          }}>{label("开始备份", "Start backup")}</a>
        </Button> : <Button disabled={!ready} onClick={() => void run(download)}>{label("开始备份", "Start backup")}</Button>}
        {bytes !== null && <><span className="text-sm tabular-nums">{label("已接收", "Received")} {bytes.toLocaleString()} B</span>
          <Button variant="ghost" size="sm" onClick={() => active.current?.abort()}>{label("取消", "Cancel")}</Button></>}
      </div>
      {message && <p role="status" className="break-all text-sm">{message}</p>}
      {error && <p role="alert" className="text-sm text-destructive">{error} {!config && <Button variant="ghost" size="sm" onClick={() => void load()}>{label("重试", "Retry")}</Button>}</p>}
      <BackupImportPanel userId={userId} exportBusy={busy} onBusyChange={setImportBusy} />
    </div>
  </SettingsSection>
}
