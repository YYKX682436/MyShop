"use client"

import { useEffect, useRef, useState } from "react"
import { usePathname } from "next/navigation"
import { toast } from "sonner"
import { Dialog, DialogContent, DialogHeader, DialogTitle } from "@/components/ui/dialog"
import { Button } from "@/components/ui/button"
import { MarkdownContent } from "@/components/shared/markdown-content"
import { useSupportIdentity } from "@/hooks/use-support-identity"
import { announcementApi, type SiteAnnouncement } from "@/services/api"
import { popupReceiptKey, popupRouteAllowed } from "@/lib/notification-popup"
import { notifyMessagesChanged, useMessageSummary } from "./message-summary"

// Memory fallback also prevents a repeat when a WebView denies sessionStorage.
const closedThisVisit = new Set<string>()
function wasClosed(key: string) {
  if (closedThisVisit.has(key)) return true
  try { return sessionStorage.getItem(key) === "1" } catch { return false }
}

export function AnnouncementPopup({ enabled }: { enabled: boolean }) {
  const identity = useSupportIdentity()
  const pathname = usePathname()
  const { popups } = useMessageSummary()
  const [otherDialog, setOtherDialog] = useState(false)
  const [foreground, setForeground] = useState(true)
  const [busy, setBusy] = useState(false)
  const [, render] = useState(0)
  const currentIdentity = useRef(identity)
  useEffect(() => { currentIdentity.current = identity }, [identity])
  const controller = useRef<AbortController | null>(null)
  const allowed = enabled && !!identity && popupRouteAllowed(pathname)

  useEffect(() => {
    controller.current?.abort()
    setBusy(false)
    if (allowed) notifyMessagesChanged()
    return () => controller.current?.abort()
  }, [identity, pathname, allowed])

  useEffect(() => {
    const update = () => {
      setForeground(document.visibilityState === "visible")
      const popup = document.querySelector("[data-notification-popup]")
      setOtherDialog(Array.from(document.querySelectorAll('[role="dialog"], [role="alertdialog"], dialog[open]'))
        .some(element => !element.hasAttribute("data-notification-popup") && !(popup && element.classList.contains("product-image-viewer"))))
    }
    const observer = new MutationObserver(update)
    observer.observe(document.body, { childList: true, subtree: true, attributes: true, attributeFilter: ["open", "role"] })
    document.addEventListener("visibilitychange", update)
    update()
    return () => { observer.disconnect(); document.removeEventListener("visibilitychange", update) }
  }, [])

  const candidate = allowed && foreground && !otherDialog
    ? popups.find(candidate => !wasClosed(popupReceiptKey(identity, candidate))) : undefined

  const [verified, setVerified] = useState<{ key: string; source: SiteAnnouncement; value: SiteAnnouncement } | null>(null)
  const candidateKey = candidate ? popupReceiptKey(identity, candidate) : ""
  useEffect(() => {
    if (!candidate) { setVerified(null); return }
    const request = new AbortController()
    // A queued announcement may have been withdrawn since the shared summary loaded.
    // Validate it just before display; this is event-driven, with no extra polling.
    announcementApi.popups(request.signal, candidate.id).then(rows => {
      if (request.signal.aborted) return
      const current = rows.find(row => popupReceiptKey(identity, row) === candidateKey)
      setVerified(current ? { key: candidateKey, source: candidate, value: current } : null)
    }).catch(() => { if (!request.signal.aborted) setVerified(null) })
    return () => request.abort()
  }, [candidate, candidateKey, identity])
  const item = verified?.key === candidateKey && candidate
    ? verified.source === candidate ? verified.value : candidate : undefined

  async function close() {
    if (!item || busy) return
    const viewer = identity
    const key = popupReceiptKey(viewer, item)
    const request = new AbortController()
    controller.current = request
    setBusy(true)
    try {
      await announcementApi.closePopup(item, request.signal)
      if (request.signal.aborted || currentIdentity.current !== viewer) return
      closedThisVisit.add(key)
      try { sessionStorage.setItem(key, "1") } catch { /* Restricted WebView: use this-visit memory. */ }
      render(value => value + 1)
    } catch (error) {
      if (!request.signal.aborted && currentIdentity.current === viewer) {
        toast.error(error instanceof Error ? error.message : "关闭记录失败，请重试")
        notifyMessagesChanged()
      }
    } finally { if (!request.signal.aborted && currentIdentity.current === viewer) setBusy(false) }
  }

  const closeRef = useRef(() => {})
  useEffect(() => { closeRef.current = () => { void close() } })
  const itemId = item?.id
  useEffect(() => {
    if (!itemId) return
    const Watcher = (window as Window & { CloseWatcher?: new () => EventTarget & { destroy(): void } }).CloseWatcher
    if (!Watcher) return
    try {
      const watcher = new Watcher()
      watcher.addEventListener("close", () => {
        if (!document.querySelector(".product-image-viewer")) closeRef.current()
      })
      return () => watcher.destroy()
    } catch { /* WebViews without CloseWatcher retain Escape and the visible close controls. */ }
  }, [itemId])

  return <Dialog open={!!item} onOpenChange={open => { if (!open) void close() }}>
    {item && <DialogContent data-notification-popup aria-describedby={undefined}
      className="flex max-h-[85dvh] max-w-2xl flex-col overflow-hidden"
      onOpenAutoFocus={event => { event.preventDefault(); document.getElementById("announcement-popup-close")?.focus() }}>
      <DialogHeader className="shrink-0 pr-7"><DialogTitle>{item.title || "网站公告"}</DialogTitle></DialogHeader>
      <div className="min-h-0 overflow-y-auto overscroll-contain"><MarkdownContent value={item.body} /></div>
      <div className="flex shrink-0 justify-end"><Button id="announcement-popup-close" type="button" disabled={busy} onClick={() => void close()}>{busy ? "记录中…" : "关闭"}</Button></div>
    </DialogContent>}
  </Dialog>
}
