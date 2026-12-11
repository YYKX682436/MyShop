"use client"

import { useEffect, useId, useRef, useState } from "react"
import { Download, KeyRound } from "lucide-react"
import { Button } from "@/components/ui/button"
import { Switch } from "@/components/ui/switch"
import { copyText } from "@/lib/clipboard"
import { useLocale } from "@/lib/context"
import { ApiError, getApiErrorMessage, userApi } from "@/services/api"
import type { MerchantApiSettings } from "@/types"

type SecretDialog = { kind: "confirm" } | { kind: "secret"; value: string }

export function SupplyApiSettings({ userId }: { userId: string }) {
  const { t } = useLocale()
  const titleId = useId()
  const dialog = useRef<HTMLDialogElement>(null)
  const copyButton = useRef<HTMLButtonElement>(null)
  const [settings, setSettings] = useState<MerchantApiSettings | null>(null)
  const [panel, setPanel] = useState<SecretDialog | null>(null)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState("")
  const [copyMessage, setCopyMessage] = useState("")

  useEffect(() => {
    const controller = new AbortController()
    userApi.getOpenApi(userId, controller.signal).then(data => {
      if (!controller.signal.aborted) setSettings(data)
    }).catch(() => {})
    return () => controller.abort()
  }, [userId])

  useEffect(() => {
    const element = dialog.current
    if (!panel || !element) return
    if (!element.open) element.showModal()
    if (panel.kind === "secret") copyButton.current?.focus()
  }, [panel])

  if (!settings?.enabled || !settings.app_id) return null

  const hasSecret = Boolean(settings.secret_suffix)

  async function issueSecret(reset: boolean) {
    if (busy) return
    setBusy(true)
    setError("")
    try {
      const { app_secret } = await userApi.rotateOpenApi(userId, reset)
      setSettings(current => current && { ...current, secret_suffix: app_secret.slice(-4) })
      setPanel({ kind: "secret", value: app_secret })
    } catch (err) {
      setError(getApiErrorMessage(err, t))
      if (err instanceof ApiError && [403, 409].includes(err.status)) {
        dialog.current?.close()
        await userApi.getOpenApi(userId).then(setSettings).catch(() => setSettings(null))
      }
    } finally {
      setBusy(false)
    }
  }

  async function changeCatalog(splitSpecs: boolean) {
    if (busy) return
    setBusy(true)
    setError("")
    try {
      setSettings(await userApi.updateOpenApiCatalog(userId, splitSpecs))
    } catch (err) {
      setError(getApiErrorMessage(err, t))
      if (err instanceof ApiError && [403, 409].includes(err.status)) {
        await userApi.getOpenApi(userId).then(setSettings).catch(() => setSettings(null))
      }
    } finally {
      setBusy(false)
    }
  }

  function start() {
    setError("")
    if (hasSecret) setPanel({ kind: "confirm" })
    else void issueSecret(false)
  }

  function closeDialog() {
    setPanel(null)
    setCopyMessage("")
  }

  async function copySecret(value: string) {
    const copied = await copyText(value)
    setCopyMessage(copied ? t("supplyApi.secretCopied") : t("my.copyFailed"))
  }

  return (
    <section className="settings-section" aria-labelledby={titleId}>
      <header className="settings-section-header flex flex-wrap items-center justify-between gap-2">
        <h2 id={titleId} className="flex items-center gap-2 text-base font-semibold">
          <KeyRound className="size-4 text-primary" aria-hidden="true" />
          {t("supplyApi.title")}
        </h2>
        <Button asChild variant="outline" size="sm">
          <a href="/docs/myshop-supply-api.md" download>
            <Download aria-hidden="true" />
            {t("supplyApi.downloadGuide")}
          </a>
        </Button>
      </header>
      <div className="settings-section-content space-y-3">
        <div className="flex flex-wrap items-end justify-between gap-3">
          <dl className="grid grid-cols-[auto_1fr] items-baseline gap-x-3 gap-y-2 text-sm">
            <dt className="text-muted-foreground">App ID</dt>
            <dd><code className="select-all">{settings.app_id}</code></dd>
            {hasSecret && <>
              <dt className="text-muted-foreground">App Secret</dt>
              <dd><code>••••{settings.secret_suffix}</code></dd>
            </>}
          </dl>
          <Button type="button" size="sm" variant={hasSecret ? "outline" : "default"} disabled={busy} onClick={start}>
            {t(hasSecret ? "supplyApi.resetSecret" : "supplyApi.generateSecret")}
          </Button>
        </div>
        <div className="flex min-h-11 items-center justify-between gap-3 border-t border-border-subtle pt-3">
          <div className="min-w-0 space-y-1">
            <label htmlFor={`${titleId}-split`} className="block text-sm font-medium">{t("supplyApi.splitVariants")}</label>
            <p id={`${titleId}-split-hint`} className="text-sm text-muted-foreground">{t("supplyApi.splitVariantsHint")}</p>
          </div>
          <Switch
            id={`${titleId}-split`}
            aria-describedby={`${titleId}-split-hint`}
            checked={settings.split_specs === true}
            disabled={busy}
            onCheckedChange={checked => void changeCatalog(checked)}
          />
        </div>
        {error && !panel && <p role="alert" className="text-sm text-destructive">{error}</p>}
      </div>

      <dialog
        ref={dialog}
        aria-labelledby={`${titleId}-dialog`}
        aria-describedby={`${titleId}-hint`}
        className="m-auto max-h-[85dvh] w-[min(30rem,calc(100%-2rem))] overflow-y-auto rounded-surface bg-surface p-5 text-foreground shadow-xl"
        onClose={closeDialog}
        onCancel={event => { if (busy) event.preventDefault() }}
      >
        {panel && <div className="space-y-4">
          <div className="space-y-1">
            <h1 id={`${titleId}-dialog`} className="text-lg font-semibold">
              {panel.kind === "confirm" ? t("supplyApi.resetSecret") : "App Secret"}
            </h1>
            <p id={`${titleId}-hint`} className="text-sm text-muted-foreground">
              {t(panel.kind === "confirm" ? "supplyApi.resetHint" : "supplyApi.oneTimeSecret")}
            </p>
          </div>
          {panel.kind === "secret" && <>
            <code className="block select-all break-all rounded-control bg-surface-muted p-3 text-sm">{panel.value}</code>
            <p role="status" className="text-sm text-muted-foreground">{copyMessage}</p>
          </>}
          {error && panel.kind === "confirm" && <p role="alert" className="text-sm text-destructive">{error}</p>}
          <div className="flex flex-wrap justify-end gap-2">
            <form method="dialog">
              <Button type="submit" variant="outline" disabled={busy}>
                {t(panel.kind === "confirm" ? "common.cancel" : "common.close")}
              </Button>
            </form>
            {panel.kind === "confirm" ? (
              <Button type="button" variant="destructive" disabled={busy} onClick={() => void issueSecret(true)}>
                {t("supplyApi.resetSecret")}
              </Button>
            ) : (
              <Button ref={copyButton} type="button" onClick={() => void copySecret(panel.value)}>
                {t("supplyApi.copySecret")}
              </Button>
            )}
          </div>
        </div>}
      </dialog>
    </section>
  )
}
