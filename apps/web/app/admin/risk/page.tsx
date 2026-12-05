"use client"

import { useCallback, useEffect, useRef, useState } from "react"
import { Save } from "lucide-react"
import { toast } from "sonner"

import { AdminPage, PageHeader, SettingsSection } from "@/components/admin/shared"
import { Button } from "@/components/ui/button"
import { Input } from "@/components/ui/input"
import { Switch } from "@/components/ui/switch"
import { useLocale } from "@/lib/context"
import { useAdminPageRefresh, useRequestGuard } from "@/lib/admin-page-requests"
import { adminRiskApi, requestOrThrow } from "@/services/api"
import type { RiskConfig } from "@/types"

type RiskNumericKey = Exclude<keyof RiskConfig, "turnstile_enabled" | "device_rate_limit_enabled">
const CONFIG_NUMBER_LIMITS: Record<RiskNumericKey, { min: number; max: number }> = {
  rate_limit_per_second: { min: 1, max: 1000 },
  login_requests_per_minute: { min: 1, max: 120 },
  register_requests_per_minute: { min: 1, max: 60 },
  device_order_limit_per_hour: { min: 1, max: 1000 },
  device_login_limit_per_hour: { min: 1, max: 1000 },
  device_register_limit_per_hour: { min: 1, max: 1000 },
  max_purchase_per_user: { min: 1, max: 999 },
  order_expire_minutes: { min: 1, max: 1440 },
}

export default function AdminRiskPage() {
  const { t } = useLocale()
  const [config, setConfig] = useState<RiskConfig | null>(null)
  const [configLoading, setConfigLoading] = useState(true)
  const [configError, setConfigError] = useState(false)
  const [saving, setSaving] = useState(false)
  const [toggling, setToggling] = useState(false)
  const togglingRef = useRef(false)
  const savedConfig = useRef<RiskConfig | null>(null)
  const draftVersion = useRef(0)
  const startConfigRequest = useRequestGuard()

  const loadConfig = useCallback(async () => {
    const current = startConfigRequest()
    const version = draftVersion.current
    setConfigLoading(true)
    setConfigError(false)
    try {
      const data = await requestOrThrow(() => adminRiskApi.getConfig())
      if (!current()) return
      if (version !== draftVersion.current) { setConfigError(true); return }
      setConfig(data)
      savedConfig.current = data
    } catch {
      if (current()) setConfigError(true)
    } finally {
      if (current()) setConfigLoading(false)
    }
  }, [startConfigRequest])


  useEffect(() => { void loadConfig() }, [loadConfig])
  const { refresh, refreshing } = useAdminPageRefresh(loadConfig)
  const requestRefresh = () => {
    if (savedConfig.current && JSON.stringify(savedConfig.current) !== JSON.stringify(config) && !window.confirm(t("admin.refreshDiscardDraft"))) return
    void refresh()
  }

  const handleToggle = async (key: "turnstile_enabled" | "device_rate_limit_enabled", value: boolean) => {
    if (!config || togglingRef.current) return
    togglingRef.current = true
    setToggling(true)
    const previous = config[key]
    draftVersion.current += 1
    setConfig((current) => current ? ({ ...current, [key]: value }) : current)
    try {
      await requestOrThrow(() => adminRiskApi.updateConfig({ [key]: value }))
      if (savedConfig.current) savedConfig.current = { ...savedConfig.current, [key]: value }
      try {
        const authoritative = await requestOrThrow(() => adminRiskApi.getConfig())
        const actual = authoritative[key] ?? value
        setConfig((current) => current ? ({ ...current, [key]: actual }) : current)
        if (savedConfig.current) savedConfig.current = { ...savedConfig.current, [key]: actual }
      } catch { setConfigError(true) }
      toast.success(t("admin.riskSaved"))
    } catch (requestError: unknown) {
      setConfig((current) => current ? ({ ...current, [key]: previous }) : current)
      toast.error(requestError instanceof Error ? requestError.message : t("admin.riskSaveFailed"))
    } finally {
      togglingRef.current = false
      setToggling(false)
    }
  }

  const handleSaveConfig = async () => {
    if (!config) return
    const version = draftVersion.current
    setSaving(true)
    try {
      await requestOrThrow(() => adminRiskApi.updateConfig(config))
      savedConfig.current = config
      if (version === draftVersion.current) await loadConfig()
      toast.success(t("admin.riskSaved"))
    } catch (requestError: unknown) {
      toast.error(requestError instanceof Error ? requestError.message : t("admin.riskSaveFailed"))
    } finally {
      setSaving(false)
    }
  }

  const configNumber = (key: RiskNumericKey, label: string) => {
    const { min, max } = CONFIG_NUMBER_LIMITS[key]
    return (
      <label className="flex flex-col gap-1.5 text-sm">
        <span className="font-medium">{label}</span>
        <Input
          type="number"
          min={min}
          max={max}
          step={1}
          value={config![key]}
          onChange={(event) => {
            draftVersion.current += 1
            setConfig((current) => current
              ? { ...current, [key]: Number(event.target.value) || 0 }
              : current)
          }}
        />
      </label>
    )
  }

  const header = <PageHeader title={t("admin.risk")} description={t("admin.riskDesc")} onRefresh={requestRefresh} refreshing={refreshing} refreshDisabled={saving || toggling} />
  if (configLoading && !config) return <AdminPage>{header}<div className="h-64 animate-pulse rounded-card border border-border-subtle bg-surface-muted" role="status" aria-label={t("common.loading")} /></AdminPage>
  if (configError && !config) return <AdminPage>{header}<div className="flex flex-col items-center gap-3 rounded-card border border-destructive/30 bg-destructive/5 px-4 py-12 text-center text-sm text-destructive"><span>{t("admin.loadError")}</span><Button type="button" variant="outline" onClick={requestRefresh}>{t("common.retry")}</Button></div></AdminPage>

  if (!config) return null

  return (
    <AdminPage>
      {header}
      {configError && <div role="alert" className="flex items-center gap-3 text-sm text-destructive">{t("admin.loadError")}<Button type="button" variant="outline" size="sm" onClick={requestRefresh}>{t("common.retry")}</Button></div>}
      <div className="grid gap-6 lg:grid-cols-2">
        <div className="flex flex-col gap-6">
          <SettingsSection title={t("admin.turnstileTitle")} description={t("admin.turnstileDescription")}>
            <div className="flex items-center justify-between gap-4"><span className="text-sm font-medium">{t("admin.turnstileLabel")}</span><Switch checked={config.turnstile_enabled} onCheckedChange={(checked) => void handleToggle("turnstile_enabled", checked)} disabled={toggling || saving || refreshing} aria-label={t("admin.turnstileLabel")} /></div>
          </SettingsSection>
          <SettingsSection title={t("admin.generalLimits")}>
            <div className="grid gap-4 sm:grid-cols-2">{configNumber("rate_limit_per_second", t("admin.ratePerSecond"))}{configNumber("login_requests_per_minute", t("admin.loginRequestsPerMinute"))}{configNumber("register_requests_per_minute", t("admin.registerRequestsPerMinute"))}{configNumber("max_purchase_per_user", t("admin.maxPurchasePerUser"))}{configNumber("order_expire_minutes", t("admin.orderExpire"))}</div>
          </SettingsSection>
        </div>
        <SettingsSection title={t("admin.deviceRateLimitTitle")} description={t("admin.deviceRateLimitDescription")}>
          <div className="space-y-4"><div className="flex items-center justify-between gap-4"><span className="text-sm font-medium">{t("admin.deviceRateLimitLabel")}</span><Switch checked={config.device_rate_limit_enabled} onCheckedChange={(checked) => void handleToggle("device_rate_limit_enabled", checked)} disabled={toggling || saving || refreshing} aria-label={t("admin.deviceRateLimitLabel")} /></div><p className="text-xs text-muted-foreground">{t("admin.instantApplyHint")}</p><div className="grid gap-4 sm:grid-cols-2">{configNumber("device_order_limit_per_hour", t("admin.deviceOrderLimit"))}{configNumber("device_login_limit_per_hour", t("admin.deviceLoginLimit"))}{configNumber("device_register_limit_per_hour", t("admin.deviceRegisterLimit"))}</div></div>
        </SettingsSection>
      </div>
      <div className="flex justify-end"><Button type="button" onClick={() => void handleSaveConfig()} disabled={saving || toggling || refreshing}><Save className="h-4 w-4" aria-hidden="true" />{saving ? t("admin.saving") : t("admin.saveRiskConfig")}</Button></div>


    </AdminPage>
  )
}
