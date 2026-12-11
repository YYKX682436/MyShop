"use client"

import { useEffect, useId, useState } from "react"
import { FormSection } from "@/components/admin/shared"
import { Button } from "@/components/ui/button"
import { Switch } from "@/components/ui/switch"
import { useLocale } from "@/lib/context"
import { adminUserApi, getApiErrorMessage } from "@/services/api"

export function MerchantApiSettingsCard({ userId }: { userId: string }) {
  const { t } = useLocale()
  const id = useId()
  const [enabled, setEnabled] = useState<boolean | null>(null)
  const [busy, setBusy] = useState(false)
  const [retry, setRetry] = useState(0)
  const [error, setError] = useState("")

  useEffect(() => {
    const controller = new AbortController()
    adminUserApi.getOpenApi(userId, controller.signal).then(data => {
      if (controller.signal.aborted) return
      setEnabled(data.enabled)
      setError("")
    }).catch((err) => {
      if (!controller.signal.aborted) setError(getApiErrorMessage(err, t))
    })
    return () => controller.abort()
  }, [userId, retry, t])

  async function update(next: boolean) {
    setBusy(true)
    setError("")
    try {
      const data = await adminUserApi.saveOpenApi(userId, next)
      setEnabled(data.enabled)
    } catch (err) {
      setError(getApiErrorMessage(err, t))
    } finally {
      setBusy(false)
    }
  }

  return (
    <FormSection title={t("supplyApi.title")} className="lg:col-span-2">
      <div className="flex min-h-10 items-center justify-between gap-4" aria-busy={busy || enabled === null && !error}>
        <label htmlFor={id} className="text-sm">{t("admin.merchantApiEnabled")}</label>
        <Switch id={id} checked={enabled === true} disabled={busy || enabled === null} onCheckedChange={checked => void update(checked)} />
      </div>
      {error && <div role="alert" className="mt-2 flex items-center gap-2 text-sm text-destructive">
        {error}
        {enabled === null && <Button variant="outline" size="sm" onClick={() => setRetry(n => n + 1)}>{t("common.retry")}</Button>}
      </div>}
    </FormSection>
  )
}
