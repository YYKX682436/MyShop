import type { TranslationKey } from "@/lib/i18n"
import type { WithdrawalStatus } from "@/types"

export const withdrawalStatusLabels = {
  PENDING: "my.withdrawPending",
  COMPLETED: "my.withdrawCompleted",
  REJECTED: "my.withdrawRejected",
  CANCELLED: "my.withdrawCancelled",
} as const satisfies Record<WithdrawalStatus, TranslationKey>
