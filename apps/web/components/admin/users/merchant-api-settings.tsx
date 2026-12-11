"use client"

import { useEffect, useId, useState } from "react"
import { Download } from "lucide-react"
import { ConfirmAlert, FormSection } from "@/components/admin/shared"
import { Button } from "@/components/ui/button"
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from "@/components/ui/dialog"
import { Textarea } from "@/components/ui/textarea"
import { useLocale } from "@/lib/context"
import { adminUserApi, requestOrThrow } from "@/services/api"
import type { MerchantApiSettings } from "@/types"

export function MerchantApiSettingsCard({ userId }: { userId: string }) {
  const { t } = useLocale()
  const id = useId()
  const [settings, setSettings] = useState<MerchantApiSettings | null>(null)
  const [draftIps, setDraftIps] = useState("")
  const [enabled, setEnabled] = useState(false)
  const [secret, setSecret] = useState("")
  const [confirm, setConfirm] = useState(false)
  const [busy, setBusy] = useState(false)
  const [retry, setRetry] = useState(0)
  const [error, setError] = useState("")
  const [saved, setSaved] = useState(false)

  useEffect(() => {
    let active = true
    requestOrThrow(() => adminUserApi.getOpenApi(userId)).then(data => {
      if (!active) return
      setSettings(data)
      setEnabled(data.enabled)
      setDraftIps(data.ip_whitelist)
      setError("")
    }).catch(e => { if (active) setError(e.message) })
    return () => { active = false }
  }, [userId, retry])

  async function rotate() {
    setBusy(true)
    setError("")
    setSaved(false)
    try {
      const { app_secret } = await requestOrThrow(() => adminUserApi.rotateOpenApi(userId))
      setSecret(app_secret)
      setSettings(current => current && { ...current, secret_suffix: app_secret.slice(-4) })
    } catch (e) { setError(e instanceof Error ? e.message : t("admin.saveFailed")) }
    finally { setBusy(false); setConfirm(false) }
  }

  async function save() {
    setBusy(true)
    setError("")
    setSaved(false)
    try {
      const data = await requestOrThrow(() => adminUserApi.saveOpenApi(userId, enabled, draftIps))
      setSettings(data)
      setDraftIps(data.ip_whitelist)
      setSaved(true)
    } catch (e) { setError(e instanceof Error ? e.message : t("admin.saveFailed")) }
    finally { setBusy(false) }
  }

  return <FormSection title={t("admin.merchantApi")} className="lg:col-span-2">
    <div className="mb-3 flex justify-end">
      <Button asChild size="sm" variant="outline">
        <a href="/docs/myshop-supply-api.md" download>
          <Download aria-hidden="true" />
          {t("admin.downloadMerchantApiGuide")}
        </a>
      </Button>
    </div>
    {settings && <form aria-label={t("admin.merchantApi")} onSubmit={e => { e.preventDefault(); void save() }} className="grid gap-4 sm:grid-cols-2">
      <div className="space-y-2">
        <p className="text-sm">appId <code>{settings.app_id}</code></p>
        <div className="flex flex-wrap items-center gap-3">
          {settings.secret_suffix && <code>••••{settings.secret_suffix}</code>}
          <Button type="button" size="sm" variant="outline" disabled={busy}
            onClick={() => settings.secret_suffix ? setConfirm(true) : void rotate()}>
            {t(settings.secret_suffix ? "admin.rotateSecret" : "admin.generateSecret")}
          </Button>
        </div>
      </div>
      {settings.secret_suffix && <div className="grid gap-2">
        <label htmlFor={id} className="text-sm">{t("admin.allowIps")}</label>
        <Textarea id={id} rows={2} maxLength={4096} value={draftIps} disabled={busy} spellCheck={false}
          onChange={e => { setDraftIps(e.target.value); setSaved(false) }} />
        <div className="flex items-center gap-2">
          <input type="checkbox" id={id + "-enabled"} checked={enabled} disabled={busy}
            onChange={e => { setEnabled(e.target.checked); setSaved(false) }} />
          <label className="text-sm" htmlFor={id + "-enabled"}>{t("admin.merchantApiEnabled")}</label>
          <Button className="ml-auto" size="sm" disabled={busy || enabled === settings.enabled && draftIps === settings.ip_whitelist}>
            {t("admin.save")}
          </Button>
        </div>
      </div>}
    </form>}
    <p role="status" className="text-sm">{saved && t("admin.merchantApiSaved")}</p>
    {error && <div role="alert" className="text-sm text-destructive">{error} {!settings &&
      <Button variant="outline" size="sm" onClick={() => setRetry(n => n + 1)}>{t("common.retry")}</Button>}</div>}
    <ConfirmAlert open={confirm} onOpenChange={setConfirm} title={t("admin.rotateSecret")} description={t("admin.rotateSecretHint")}
      confirmLabel={t("admin.rotateSecret")} cancelLabel={t("admin.cancel")} onConfirm={() => void rotate()} loading={busy} destructive />
    <Dialog open={!!secret} onOpenChange={open => { if (!open) setSecret("") }}>
      <DialogContent>
        <DialogHeader><DialogTitle>appSecret</DialogTitle><DialogDescription>{t("admin.oneTimeSecret")}</DialogDescription></DialogHeader>
        <code className="select-all break-all rounded bg-surface-muted p-3">{secret}</code>
        <DialogFooter><Button onClick={() => setSecret("")}>{t("common.close")}</Button></DialogFooter>
      </DialogContent>
    </Dialog>
  </FormSection>
}
