"use client"

import { useEffect, useState, type FormEvent } from "react"
import { toast } from "sonner"
import { WithdrawalQr } from "@/components/shared/withdrawal-qr"
import { Button } from "@/components/ui/button"
import { Input } from "@/components/ui/input"
import { useLocale } from "@/lib/context"
import { formatDateTime, formatYuan } from "@/lib/utils"
import { withdrawalStatusLabels } from "@/lib/withdrawal"
import { getApiErrorMessage, withdrawalApi } from "@/services/api"
import type { WithdrawalRequest } from "@/types"

const allowedTypes = ["image/jpeg", "image/png", "image/webp", "image/gif"]

export function WithdrawalPanel({ enabled, min, max, balance, onBalanceChanged }: {
  enabled: boolean
  min: number
  max: number
  balance: number
  onBalanceChanged: () => void
}) {
  const { t, locale } = useLocale()
  const [requests, setRequests] = useState<WithdrawalRequest[]>([])
  const [page, setPage] = useState(1)
  const [total, setTotal] = useState(0)
  const [loading, setLoading] = useState(true)
  const [failed, setFailed] = useState(false)
  const [retry, setRetry] = useState(0)
  const [busy, setBusy] = useState(false)
  const [amount, setAmount] = useState("")
  const [payee, setPayee] = useState<string>()
  const [file, setFile] = useState<File>()

  useEffect(() => {
    const controller = new AbortController()
    setLoading(true)
    setFailed(false)
    withdrawalApi.list(1, controller.signal).then(result => {
      if (controller.signal.aborted) return
      setRequests(result.list)
      setTotal(result.pagination.total)
      setPage(1)
    }).catch(() => { if (!controller.signal.aborted) setFailed(true) })
      .finally(() => { if (!controller.signal.aborted) setLoading(false) })
    return () => controller.abort()
  }, [retry])

  const latest = requests[0]
  const pending = latest?.status === "PENDING"
  const name = payee ?? latest?.payee_name ?? ""
  const availableMax = Math.min(balance, max)
  const amountValue = Number(amount)
  const qr = file ?? latest?.id
  const canSubmit = !loading && !failed && !pending && !busy && !!qr && !!name.trim()
    && /^\d+(\.\d{1,2})?$/.test(amount) && amountValue >= min && amountValue <= availableMax

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!canSubmit || !qr) return
    setBusy(true)
    try {
      const request = await withdrawalApi.submit(amount, name.trim(), qr)
      setRequests(current => [request, ...current])
      setTotal(value => value + 1)
      setAmount("")
      setFile(undefined)
      setPayee(undefined)
      onBalanceChanged()
      toast.success(t("my.withdrawPending"))
    } catch (error) {
      toast.error(getApiErrorMessage(error, t))
      // Another tab can submit or replace the latest reusable QR before this request.
      setRetry(value => value + 1)
    } finally { setBusy(false) }
  }

  async function cancel(id: string) {
    setBusy(true)
    try {
      const request = await withdrawalApi.cancel(id)
      setRequests(current => current.map(row => row.id === id ? request : row))
      onBalanceChanged()
      toast.success(t("my.withdrawCancelled"))
    } catch (error) {
      toast.error(getApiErrorMessage(error, t))
      setRetry(value => value + 1)
    } finally { setBusy(false) }
  }

  async function loadMore() {
    setBusy(true)
    try {
      const result = await withdrawalApi.list(page + 1)
      setRequests(current => [...current, ...result.list.filter(row => !current.some(existing => existing.id === row.id))])
      setTotal(result.pagination.total)
      setPage(page + 1)
    } catch (error) { toast.error(getApiErrorMessage(error, t)) }
    finally { setBusy(false) }
  }

  return <>
    {enabled && !pending && <section className="content-surface rounded-card p-4 sm:p-5" aria-label={t("my.withdraw")}>
      <form onSubmit={submit} className="max-w-sm space-y-4">
        <div className="space-y-1.5">
          <label htmlFor="withdraw-amount" className="block text-sm font-medium">{t("my.withdrawAmount")}</label>
          <div className="flex items-center gap-2">
            <Input id="withdraw-amount" name="amount" type="number" inputMode="decimal" min={min} max={availableMax} step="0.01" required value={amount} onChange={event => setAmount(event.target.value)} aria-describedby="withdraw-limit" className="h-11 text-base" />
            <Button type="button" variant="outline" disabled={availableMax < min} onClick={() => setAmount(availableMax.toFixed(2))}>{t("my.withdrawAll")}</Button>
          </div>
          <p id="withdraw-limit" className="text-xs text-muted-foreground">{formatYuan(min)} – {formatYuan(max)}</p>
        </div>
        <div className="space-y-1.5">
          <label htmlFor="withdraw-payee" className="block text-sm font-medium">{t("my.withdrawPayee")}</label>
          <Input id="withdraw-payee" name="payee_name" required maxLength={50} value={name} onChange={event => setPayee(event.target.value)} className="h-11 text-base" />
        </div>
        <div className="space-y-1.5">
          <label htmlFor="withdraw-qr" className="block text-sm font-medium">{t(latest ? "my.withdrawQrReplace" : "my.withdrawQr")}</label>
          <div className="flex items-center gap-2">
            {qr && <WithdrawalQr id={latest?.id} file={file} />}
            <Input id="withdraw-qr" name="qr" type="file" accept={allowedTypes.join(",")} required={!qr} onChange={event => {
              const selected = event.currentTarget.files?.[0]
              if (selected && (!allowedTypes.includes(selected.type) || selected.size > 10 * 1024 * 1024 || selected.size === 0)) {
                toast.error(t("my.withdrawQrInvalid"))
                event.currentTarget.value = ""
                setFile(undefined)
              } else setFile(selected)
            }} className="h-11 min-w-0 cursor-pointer" />
          </div>
        </div>
        <Button type="submit" disabled={!canSubmit} className="w-full sm:w-auto">{busy ? t("admin.processing") : t("my.withdrawSubmit")}</Button>
      </form>
    </section>}
    {(failed || requests.length > 0) && <section className="space-y-3" aria-labelledby="withdraw-history">
      <h2 id="withdraw-history" className="text-lg font-semibold">{t("my.withdrawHistory")}</h2>
      {failed && <Button type="button" variant="outline" disabled={loading} onClick={() => setRetry(value => value + 1)}>{t("common.retry")}</Button>}
      {requests.length > 0 && <ul className="divide-y divide-border-subtle rounded-card border border-border-subtle bg-surface px-4">
        {requests.map(request => <li key={request.id} className="flex flex-wrap items-center justify-between gap-x-4 gap-y-2 py-3">
          <div className="min-w-0">
            <div className="flex flex-wrap items-baseline gap-x-2"><span className="font-semibold tabular-nums">{formatYuan(request.amount)}</span><span className="text-sm text-muted-foreground">{t(withdrawalStatusLabels[request.status])}</span></div>
            <time dateTime={request.created_at} className="block text-xs text-muted-foreground">{formatDateTime(request.created_at, locale)}</time>
            {request.reject_reason && <p className="mt-1 whitespace-pre-wrap break-words text-sm">{request.reject_reason}</p>}
          </div>
          {request.status === "PENDING" && <Button type="button" size="sm" variant="outline" disabled={busy} onClick={() => void cancel(request.id)}>{t("my.withdrawCancel")}</Button>}
        </li>)}
      </ul>}
      {requests.length < total && <Button type="button" variant="outline" disabled={busy || loading} className="w-full" onClick={() => void loadMore()}>{t("common.loadMore")}</Button>}
    </section>}
  </>
}
