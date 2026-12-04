"use client"

import { useEffect, useId, useState, type FormEvent } from "react"
import Link from "next/link"
import { toast } from "sonner"
import {
  AdminPage, AdminPagination, DataTableShell, PageHeader,
  TableEmptyState, TableErrorState, TableLoadingState,
} from "@/components/admin/shared"
import { WithdrawalQr } from "@/components/shared/withdrawal-qr"
import {
  AlertDialog, AlertDialogCancel, AlertDialogContent, AlertDialogDescription,
  AlertDialogTitle, AlertDialogTrigger,
} from "@/components/ui/alert-dialog"
import { Button } from "@/components/ui/button"
import { Textarea } from "@/components/ui/textarea"
import { invalidateAdminAttention } from "@/lib/admin-attention"
import { useLocale } from "@/lib/context"
import { formatDateTime, formatYuan } from "@/lib/utils"
import { withdrawalStatusLabels } from "@/lib/withdrawal"
import { getApiErrorMessage, withdrawalApi } from "@/services/api"
import type { WithdrawalRequest, WithdrawalStatus } from "@/types"

const pageSize = 20
const columns = 7

export default function AdminWithdrawalsPage() {
  const { t, locale } = useLocale()
  const [status, setStatus] = useState<WithdrawalStatus>("PENDING")
  const [page, setPage] = useState(1)
  const [requests, setRequests] = useState<WithdrawalRequest[]>([])
  const [total, setTotal] = useState(0)
  const [refresh, setRefresh] = useState(0)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState("")

  useEffect(() => {
    const controller = new AbortController()
    setLoading(true)
    setError("")
    withdrawalApi.adminList(status, page, controller.signal).then(result => {
      if (controller.signal.aborted) return
      const lastPage = Math.max(1, Math.ceil(result.pagination.total / pageSize))
      if (page > lastPage) { setPage(lastPage); return }
      setRequests(result.list)
      setTotal(result.pagination.total)
    }).catch(reason => { if (!controller.signal.aborted) setError(getApiErrorMessage(reason, t)) })
      .finally(() => { if (!controller.signal.aborted) setLoading(false) })
    return () => controller.abort()
  }, [status, page, refresh, t])

  function reload() {
    setLoading(true)
    setRefresh(value => value + 1)
  }

  function resolved(result: WithdrawalRequest) {
    setRequests(current => current.filter(request => request.id !== result.id))
    invalidateAdminAttention()
    reload()
  }

  const headings = [
    t("admin.withdrawalUser"), t("admin.amount"), t("my.withdrawPayee"), t("my.withdrawQr"),
    t("admin.time"), t("admin.statusLabel"), t("admin.actions"),
  ]
  const cellClass = "px-4 py-3 align-middle"

  return <AdminPage>
    <PageHeader title={t("admin.withdrawals")} onRefresh={reload} refreshing={loading}
      actions={<select aria-label={t("admin.statusLabel")} value={status} onChange={event => {
        setStatus(event.target.value as WithdrawalStatus)
        setPage(1)
        setLoading(true)
      }} className="h-9 rounded-control border border-input bg-background px-3 text-sm">
        {(Object.keys(withdrawalStatusLabels) as WithdrawalStatus[]).map(value =>
          <option key={value} value={value}>{t(withdrawalStatusLabels[value])}</option>)}
      </select>} />
    <DataTableShell footer={<AdminPagination page={page} total={total} pageSize={pageSize} onPageChange={next => {
      setLoading(true)
      setPage(next)
    }} />}>
      <table className="admin-data-table w-full text-sm">
        <caption className="sr-only">{t("admin.withdrawals")}</caption>
        <thead className="border-b border-border bg-muted/30"><tr>{headings.map(heading =>
          <th key={heading} scope="col" className="whitespace-nowrap px-4 py-3 text-left font-medium text-muted-foreground">{heading}</th>,
        )}</tr></thead>
        <tbody>
          {loading ? <TableLoadingState colSpan={columns} />
            : error ? <TableErrorState colSpan={columns} onRetry={reload}>{error}</TableErrorState>
            : requests.length === 0 ? <TableEmptyState colSpan={columns}>{t("admin.withdrawalEmpty")}</TableEmptyState>
            : requests.map(request => <tr key={request.id} className="border-b border-border/60 last:border-0">
              <td data-label={headings[0]} className={cellClass}><Link href={`/admin/users/${request.user_id}`} className="break-all hover:underline">{request.username}</Link></td>
              <td data-label={headings[1]} className={cellClass}><span className="whitespace-nowrap font-semibold tabular-nums">{formatYuan(request.amount)}</span></td>
              <td data-label={headings[2]} className={cellClass}><span className="break-words">{request.payee_name}</span></td>
              <td data-label={headings[3]} className={cellClass}><WithdrawalQr id={request.id} admin /></td>
              <td data-label={headings[4]} className={cellClass}><time className="whitespace-nowrap" dateTime={request.created_at}>{formatDateTime(request.created_at, locale)}</time></td>
              <td data-label={headings[5]} className={cellClass}><div className="space-y-1">
                <span className="whitespace-nowrap">{t(withdrawalStatusLabels[request.status])}</span>
                {request.reject_reason && <p className="max-w-48 whitespace-pre-wrap break-words text-xs text-muted-foreground">{request.reject_reason}</p>}
              </div></td>
              <td data-label={headings[6]} className={cellClass}><div className="flex flex-wrap items-center gap-1">
                {request.status === "PENDING" && <>
                  <ReviewAction request={request} action="complete" onResolved={resolved} />
                  <ReviewAction request={request} action="reject" onResolved={resolved} />
                </>}
                <Button asChild variant="ghost" size="sm">
                  <Link href={`/admin/support?conversation=${encodeURIComponent(request.conversation_id)}`}>{t("admin.withdrawalContact")}</Link>
                </Button>
              </div></td>
            </tr>)}
        </tbody>
      </table>
    </DataTableShell>
  </AdminPage>
}

function ReviewAction({ request, action, onResolved }: {
  request: WithdrawalRequest
  action: "complete" | "reject"
  onResolved: (result: WithdrawalRequest) => void
}) {
  const { t } = useLocale()
  const reasonId = useId()
  const [open, setOpen] = useState(false)
  const [busy, setBusy] = useState(false)
  const [reason, setReason] = useState("")
  const [error, setError] = useState("")
  const reject = action === "reject"
  const label = t(reject ? "admin.withdrawalReject" : "admin.withdrawalComplete")
  const prompt = t(reject ? "admin.withdrawalRejectPrompt" : "admin.withdrawalCompletePrompt")
    .replace("{amount}", formatYuan(request.amount)).replace("{name}", request.payee_name)

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (busy) return
    setBusy(true)
    setError("")
    try {
      const result = reject ? await withdrawalApi.reject(request.id, reason.trim()) : await withdrawalApi.complete(request.id)
      setOpen(false)
      toast.success(t(withdrawalStatusLabels[result.status]))
      onResolved(result)
    } catch (failure) { setError(getApiErrorMessage(failure, t)) }
    finally { setBusy(false) }
  }

  return <AlertDialog open={open} onOpenChange={value => {
    if (busy) return
    setOpen(value)
    if (value) { setReason(""); setError("") }
  }}>
    <AlertDialogTrigger asChild><Button type="button" variant={reject ? "ghost" : "outline"} size="sm">{label}</Button></AlertDialogTrigger>
    <AlertDialogContent>
      <AlertDialogTitle>{label}</AlertDialogTitle>
      <AlertDialogDescription>{prompt}</AlertDialogDescription>
      <form onSubmit={submit} className="space-y-4">
        {reject && <div className="space-y-1.5">
          <label htmlFor={reasonId} className="text-sm font-medium">{t("admin.withdrawalRejectReason")}</label>
          <Textarea id={reasonId} value={reason} onChange={event => setReason(event.target.value)} maxLength={200} rows={3} disabled={busy} />
        </div>}
        {error && <p role="alert" className="text-sm text-destructive">{error}</p>}
        <div className="flex flex-wrap justify-end gap-2">
          <AlertDialogCancel disabled={busy}>{t("common.cancel")}</AlertDialogCancel>
          <Button type="submit" variant={reject ? "destructive" : "default"} disabled={busy}>{busy ? t("admin.processing") : label}</Button>
        </div>
      </form>
    </AlertDialogContent>
  </AlertDialog>
}
