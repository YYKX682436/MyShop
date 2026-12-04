"use client"

import { useCallback, useEffect, useState } from "react"

import { AdminPage, AdminPagination, DataTableShell, PageHeader, PageToolbar, StatusBadge, TableEmptyState, TableErrorState, TableLoadingState, maskTechnicalIdsInText } from "@/components/admin/shared"
import { useLocale } from "@/lib/context"
import { useAdminPageRefresh, useRequestGuard } from "@/lib/admin-page-requests"
import type { TranslationKey } from "@/lib/i18n"
import { formatDateTime } from "@/lib/utils"
import { adminLogApi, requestOrThrow } from "@/services/api"
import type { OperationLog } from "@/types"

const PAGE_SIZE = 20

const ACTIONS: Record<string, { key: TranslationKey; tone: "success" | "info" | "danger" | "warning" | "refunded" }> = {
  "product.create": { key: "admin.actionProductCreate", tone: "success" },
  "product.update": { key: "admin.actionProductUpdate", tone: "info" },
  "product.delete": { key: "admin.actionProductDelete", tone: "danger" },
  "cardkey.import": { key: "admin.actionCardImport", tone: "info" },
  "cardkey.invalidate": { key: "admin.actionCardInvalidate", tone: "danger" },
  "order.mark_paid": { key: "admin.actionOrderMarkPaid", tone: "warning" },
  "order.manual_deliver": { key: "admin.actionOrderManualDeliver", tone: "success" },
  "order.after_sale.apply": { key: "admin.actionOrderAfterSaleApply", tone: "info" },
  "order.after_sale.reject": { key: "admin.actionOrderAfterSaleReject", tone: "danger" },
  "order.after_sale.approve": { key: "admin.actionOrderAfterSaleApprove", tone: "success" },
  "withdrawal.complete": { key: "admin.withdrawalComplete", tone: "success" },
  "withdrawal.reject": { key: "admin.withdrawalReject", tone: "danger" },
  "order.after_sale.message": { key: "admin.actionOrderAfterSaleMessage", tone: "info" },
  "user.disable": { key: "admin.actionUserDisable", tone: "danger" },
  "user.enable": { key: "admin.actionUserEnable", tone: "success" },
  "config.update": { key: "admin.actionConfigUpdate", tone: "info" },
  "category.create": { key: "admin.actionCategoryCreate", tone: "success" },
  "category.update": { key: "admin.actionCategoryUpdate", tone: "info" },
  "category.delete": { key: "admin.actionCategoryDelete", tone: "danger" },
  "payment.create": { key: "admin.actionPaymentCreate", tone: "success" },
  "payment.update": { key: "admin.actionPaymentUpdate", tone: "info" },
  "payment.delete": { key: "admin.actionPaymentDelete", tone: "danger" },
  "user.toggle": { key: "admin.actionUserToggle", tone: "warning" },
  "user.update_profile": { key: "admin.actionUserUpdateProfile", tone: "info" },
  "user.adjust_balance": { key: "admin.actionUserAdjustBalance", tone: "warning" },
  "user.reset_password": { key: "admin.actionUserResetPassword", tone: "warning" },
  "config.user_number_update": { key: "admin.actionUserNumberUpdate", tone: "info" },
  "secret_price.create": { key: "admin.actionSecretPriceCreate", tone: "success" },
  "secret_price.update": { key: "admin.actionSecretPriceUpdate", tone: "info" },
  "secret_price.delete": { key: "admin.actionSecretPriceDelete", tone: "danger" },
}

export default function AdminOperationLogsPage() {
  const { t, locale } = useLocale()
  const [logs, setLogs] = useState<OperationLog[]>([])
  const [total, setTotal] = useState(0)
  const [page, setPage] = useState(1)
  const [actionFilter, setActionFilter] = useState("")
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState(false)
  const startRequest = useRequestGuard()

  const loadLogs = useCallback(async () => {
    const current = startRequest()
    setLoading(true)
    setError(false)
    try {
      const data = await requestOrThrow(() => adminLogApi.getList({ page, page_size: PAGE_SIZE, action: actionFilter || undefined }))
      if (!current()) return
      const lastPage = Math.max(1, Math.ceil(data.pagination.total / PAGE_SIZE))
      if (page > lastPage) { setPage(lastPage); return }
      setLogs(data.list)
      setTotal(data.pagination.total)
    } catch {
      if (!current()) return
      setLogs([])
      setTotal(0)
      setError(true)
    } finally {
      if (current()) setLoading(false)
    }
  }, [actionFilter, page, startRequest])

  useEffect(() => { void loadLogs() }, [loadLogs])
  const { refresh, refreshing } = useAdminPageRefresh(loadLogs)

  return (
    <AdminPage>
      <PageHeader title={t("admin.logs")} description={t("admin.logsDesc")} onRefresh={() => void refresh()} refreshing={refreshing} />
      <PageToolbar><select className="h-10 w-full max-w-xs rounded-control border border-input bg-surface px-3 text-sm text-foreground shadow-sm" value={actionFilter} onChange={(event) => { setActionFilter(event.target.value); setPage(1) }} aria-label={t("admin.allActionTypes")}><option value="">{t("admin.allActionTypes")}</option><option value="product">{t("admin.productOps")}</option><option value="cardkey">{t("admin.cardKeyOps")}</option><option value="order">{t("admin.orderOps")}</option><option value="withdrawal">{t("admin.withdrawalTitle")}</option><option value="user">{t("admin.userOps")}</option><option value="secret_price">{t("admin.secretPriceOps")}</option><option value="config">{t("admin.configOps")}</option><option value="category">{t("admin.categoryOps")}</option><option value="payment">{t("admin.paymentOps")}</option></select></PageToolbar>

      <DataTableShell footer={<AdminPagination page={page} total={total} pageSize={PAGE_SIZE} onPageChange={setPage} />}>
        <table className="w-full min-w-[1000px] text-sm"><thead><tr className="border-b border-border-subtle bg-surface-muted"><th className="px-4 py-3 text-left font-medium text-muted-foreground">{t("admin.time")}</th><th className="px-4 py-3 text-left font-medium text-muted-foreground">{t("admin.operator")}</th><th className="px-4 py-3 text-left font-medium text-muted-foreground">{t("admin.actionType")}</th><th className="px-4 py-3 text-left font-medium text-muted-foreground">{t("admin.targetLabel")}</th><th className="px-4 py-3 text-left font-medium text-muted-foreground">{t("admin.detailLabel")}</th><th className="px-4 py-3 text-left font-medium text-muted-foreground">{t("admin.ipLabel")}</th></tr></thead><tbody>
          {loading && <TableLoadingState colSpan={6} />}
          {!loading && error && <TableErrorState colSpan={6} onRetry={() => void loadLogs()} />}
          {!loading && !error && logs.length === 0 && <TableEmptyState colSpan={6}>{t("admin.noLogData")}</TableEmptyState>}
          {!loading && !error && logs.map((log) => { const action = ACTIONS[log.action]; const detail = maskTechnicalIdsInText(log.detail); return <tr key={log.id} className="border-b border-border-subtle last:border-0 hover:bg-surface-muted/60"><td data-label={t("admin.time")} className="whitespace-nowrap px-4 py-3 text-xs text-muted-foreground">{formatDateTime(log.created_at, locale)}</td><td data-label={t("admin.operator")} className="px-4 py-3 font-medium">{log.username}</td><td data-label={t("admin.actionType")} className="px-4 py-3"><StatusBadge label={action ? t(action.key) : t("admin.unknownAction")} tone={action?.tone || "neutral"} /></td><td data-label={t("admin.targetLabel")} className="px-4 py-3">{log.target_type}</td><td data-label={t("admin.detailLabel")} className="max-w-[28rem] truncate px-4 py-3 text-muted-foreground">{detail || t("admin.systemNoData")}</td><td data-label={t("admin.ipLabel")} className="px-4 py-3 font-mono text-xs text-muted-foreground">{log.ip_address}</td></tr> })}
        </tbody></table>
      </DataTableShell>
    </AdminPage>
  )
}
