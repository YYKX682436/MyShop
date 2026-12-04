"use client"

import { useEffect, useState } from "react"
import { ImageIcon } from "lucide-react"
import { Dialog, DialogContent, DialogTitle, DialogTrigger } from "@/components/ui/dialog"
import { useLocale } from "@/lib/context"
import { withdrawalApi } from "@/services/api"

export function WithdrawalQr({ id, admin = false, file }: { id?: string; admin?: boolean; file?: File }) {
  const { t } = useLocale()
  const [url, setUrl] = useState<string>()
  const [error, setError] = useState(false)
  const [retry, setRetry] = useState(0)

  useEffect(() => {
    const controller = new AbortController()
    let objectUrl: string | undefined
    setUrl(undefined)
    setError(false)
    const image = file ? Promise.resolve(file) : id ? withdrawalApi.qr(id, admin, controller.signal) : null
    image?.then(blob => {
      if (controller.signal.aborted) return
      objectUrl = URL.createObjectURL(blob)
      setUrl(objectUrl)
    }).catch(() => { if (!controller.signal.aborted) setError(true) })
    return () => {
      controller.abort()
      if (objectUrl) URL.revokeObjectURL(objectUrl)
    }
  }, [id, admin, file, retry])

  if (error) return <button type="button" className="text-left text-xs text-destructive underline" onClick={() => setRetry(retry + 1)}>{t("my.withdrawQrError")}</button>
  if (!url) return <span className="flex size-12 items-center justify-center rounded-control bg-muted text-muted-foreground" aria-hidden="true"><ImageIcon className="size-5" /></span>

  return <Dialog>
    <DialogTrigger asChild>
      <button type="button" aria-label={t("my.withdrawQrView")} className="flex size-12 shrink-0 items-center justify-center overflow-hidden rounded-control border border-border bg-white focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring">
        {/* eslint-disable-next-line @next/next/no-img-element */}
        <img src={url} alt="" width={48} height={48} className="size-full object-contain" />
      </button>
    </DialogTrigger>
    <DialogContent aria-describedby={undefined} className="max-h-[90dvh] max-w-lg overflow-auto">
      <DialogTitle>{t("my.withdrawQr")}</DialogTitle>
      {/* eslint-disable-next-line @next/next/no-img-element */}
      <img src={url} alt={t("my.withdrawQr")} className="mx-auto max-h-[70dvh] w-full bg-white object-contain" />
    </DialogContent>
  </Dialog>
}
