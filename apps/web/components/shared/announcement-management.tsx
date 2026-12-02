"use client"

import { useCallback, useEffect, useState } from "react"
import { toast } from "sonner"
import { Button } from "@/components/ui/button"
import { Input } from "@/components/ui/input"
import { PageHeader } from "@/components/admin/shared"
import { MarkdownEditor } from "@/components/admin/markdown-editor"
import { MediaPicker } from "@/components/admin/media-library"
import { adminUserApi, announcementApi, type SiteAnnouncement, type NotificationLevel } from "@/services/api"
import { uploadAdminImage } from "@/lib/admin-image-upload"
import { useLocale } from "@/lib/context"
import { useRouteOverlayClose } from "@/components/admin/route-overlay"
import { formatDateTime } from "@/lib/utils"

type Audience = "ALL" | "LOGGED_IN" | "LEVELS" | "USERS"

function newRequestKey() {
  if (typeof crypto.randomUUID === "function") return crypto.randomUUID()
  const bytes = crypto.getRandomValues(new Uint8Array(16))
  bytes[6] = (bytes[6] & 0x0f) | 0x40
  bytes[8] = (bytes[8] & 0x3f) | 0x80
  const hex = Array.from(bytes, value => value.toString(16).padStart(2, "0")).join("")
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
}

function audienceName(item: SiteAnnouncement, levels: NotificationLevel[]) {
  if (item.audience_type === "LOGGED_IN") return "所有已登录用户"
  if (item.audience_type === "USERS") return `指定用户（${item.audience_user_ids?.length ?? 0}）`
  if (item.audience_type !== "LEVELS") return "所有人（含游客）"
  const names = (item.audience_level_ids ?? []).map(id => levels.find(level => level.id === id)?.name ?? "已失效等级")
  if (item.audience_include_guests) names.unshift("游客（未登录）")
  return names.length ? names.join("、") : "等级范围无效"
}

export function NotificationManagement({ scope, onUploadingChange }: { scope: "admin" | "subsite"; onUploadingChange?: (uploading: boolean) => void }) {
  const { locale, t } = useLocale()
  const [items, setItems] = useState<SiteAnnouncement[]>([])
  const [levels, setLevels] = useState<NotificationLevel[]>([])
  const [selectedId, setSelectedId] = useState<string | null>(null)
  const [requestKey, setRequestKey] = useState(newRequestKey)
  const [title, setTitle] = useState("")
  const [body, setBody] = useState("")
  const [audience, setAudience] = useState<Audience>("ALL")
  const [includeGuests, setIncludeGuests] = useState(false)
  const [audienceLevels, setAudienceLevels] = useState<string[]>([])
  const [audienceUsers, setAudienceUsers] = useState<string[]>([])
  const [userSearch, setUserSearch] = useState("")
  const [userResults, setUserResults] = useState<{ id: string; username: string }[]>([])
  const [searchingUsers, setSearchingUsers] = useState(false)
  const [showInMessages, setShowInMessages] = useState(true)
  const [showAsPopup, setShowAsPopup] = useState(false)
  const [popupFrequency, setPopupFrequency] = useState<"ONCE" | "SESSION" | "DAILY">("ONCE")
  const [busy, setBusy] = useState(false)
  const [uploading, setUploading] = useState(false)
  const [loading, setLoading] = useState(true)
  const [refreshing, setRefreshing] = useState(false)
  const [error, setError] = useState("")
  const selected = items.find(item => item.id === selectedId)
  const sortedAudienceLevels = [...audienceLevels].sort()
  const savedAudienceLevels = [...(selected?.audience_level_ids ?? [])].sort()
  const channelsDirty = includeGuests !== (selected?.audience_include_guests ?? false) || showInMessages !== (selected?.show_in_messages ?? true)
    || showAsPopup !== (selected?.show_as_popup ?? false)
    || popupFrequency !== (selected?.popup_frequency ?? "ONCE")
    || JSON.stringify([...audienceUsers].sort()) !== JSON.stringify([...(selected?.audience_user_ids ?? [])].sort())
  const dirty = channelsDirty || (selected
    ? (selected.title ?? "") !== title || selected.body !== body
      || (selected.audience_type ?? "ALL") !== audience
      || JSON.stringify(sortedAudienceLevels) !== JSON.stringify(savedAudienceLevels)
    : !!title || !!body || audience !== "ALL" || audienceLevels.length > 0)
  useRouteOverlayClose(dirty, true, uploading || busy)

  useEffect(() => {
    if (!dirty) return
    const beforeUnload = (event: BeforeUnloadEvent) => { event.preventDefault(); event.returnValue = "" }
    const navigate = (event: MouseEvent) => {
      if (event.defaultPrevented || event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return
      const anchor = event.target instanceof Element ? event.target.closest("a[href]") : null
      if (!(anchor instanceof HTMLAnchorElement) || anchor.target || anchor.hasAttribute("download")) return
      if (anchor.href === window.location.href) return
      if (!window.confirm("放弃未保存的更改？")) { event.preventDefault(); event.stopPropagation() }
    }
    window.addEventListener("beforeunload", beforeUnload)
    document.addEventListener("click", navigate, true)
    return () => { window.removeEventListener("beforeunload", beforeUnload); document.removeEventListener("click", navigate, true) }
  }, [dirty])

  const load = useCallback(async (signal?: AbortSignal) => {
    const result = await announcementApi.manage(scope).list(signal)
    if (signal?.aborted) return result
    setItems(result.announcements); setLevels(result.levels)
    return result
  }, [scope])

  useEffect(() => {
    const controller = new AbortController()
    setLoading(true); setError("")
    load(controller.signal).catch(e => { if (!controller.signal.aborted) setError(e instanceof Error ? e.message : "加载失败") })
      .finally(() => { if (!controller.signal.aborted) setLoading(false) })
    return () => controller.abort()
  }, [load])

  function applySelection(item: SiteAnnouncement | null) {
    setSelectedId(item?.id ?? null)
    setRequestKey(newRequestKey())
    setTitle(item?.title ?? ""); setBody(item?.body ?? "")
    setIncludeGuests(item?.audience_include_guests ?? false)
    setAudience(item?.audience_type ?? "ALL"); setAudienceLevels(item?.audience_level_ids ?? [])
    setAudienceUsers(item?.audience_user_ids ?? []); setUserSearch(""); setUserResults([])
    setShowInMessages(item?.show_in_messages ?? true); setShowAsPopup(item?.show_as_popup ?? false)
    setPopupFrequency(item?.popup_frequency ?? "ONCE")
  }

  function select(item: SiteAnnouncement | null) {
    if (uploading) { toast.error("请等待图片上传完成"); return }
    if (dirty && !window.confirm("放弃未保存的更改？")) return
    applySelection(item)
  }

  async function refreshPage() {
    if (dirty && !window.confirm(t("admin.refreshDiscardDraft"))) return
    setRefreshing(true)
    try {
      const result = await load()
      applySelection(result.announcements.find(item => item.id === selectedId) ?? null)
      setError("")
    } catch (e) { toast.error(e instanceof Error ? e.message : t("admin.loadError")) }
    finally { setRefreshing(false) }
  }

  async function save(publish: boolean) {
    if (uploading) { toast.error("请等待图片上传完成"); return }
    if (!body.trim() || body.length > 100000) { toast.error("请填写不超过 100000 个字符的正文"); return }
    if (audience === "LEVELS" && audienceLevels.length === 0 && !includeGuests) { toast.error("请选择游客或至少一个等级"); return }
    if (audience === "USERS" && !audienceUsers.length) { toast.error("请选择至少一个用户"); return }
    if (!showInMessages && !showAsPopup) { toast.error("请选择至少一种展示方式"); return }
    setBusy(true)
    try {
      const id = selectedId
      const result = await announcementApi.manage(scope).save(id, {
        requestKey: id ? undefined : requestKey,
        title: title.trim() || null,
        body,
        audienceType: audience,
        audienceIncludeGuests: audience === "LEVELS" && includeGuests,
        audienceLevelIds: audience === "LEVELS" ? sortedAudienceLevels : [],
        audienceUserIds: audience === "USERS" ? [...audienceUsers].sort() : [],
        showInMessages, showAsPopup, popupFrequency,
        publish,
      })
      const updated = await load()
      setSelectedId(result.id); setRequestKey(newRequestKey())
      const saved = updated.announcements.find(item => item.id === result.id)
      if (saved) { setIncludeGuests(saved.audience_include_guests ?? false); setTitle(saved.title ?? ""); setBody(saved.body); setAudience(saved.audience_type ?? "ALL"); setAudienceLevels(saved.audience_level_ids ?? []); setAudienceUsers(saved.audience_user_ids ?? []);
        setShowInMessages(saved.show_in_messages ?? true); setShowAsPopup(saved.show_as_popup ?? false); setPopupFrequency(saved.popup_frequency ?? "ONCE") }
      else if (id === result.id) { setTitle(title.trim()); setBody(body) }
      toast.success(publish ? "通知已发布" : "草稿已保存")
    } catch (e) { toast.error(e instanceof Error ? e.message : "保存失败") }
    finally { setBusy(false) }
  }

  async function change(action: () => Promise<unknown>, message: string) {
    setBusy(true)
    try { await action(); await load(); toast.success(message) }
    catch (e) { toast.error(e instanceof Error ? e.message : "操作失败") }
    finally { setBusy(false) }
  }

  async function searchUsers() {
    if (scope !== "admin" || !userSearch.trim() || searchingUsers) return
    setSearchingUsers(true)
    try { const result = await adminUserApi.getList({ keyword: userSearch.trim(), is_deleted: 0, page_size: 20 }); setUserResults(result.list) }
    catch (e) { toast.error(e instanceof Error ? e.message : "用户搜索失败") }
    finally { setSearchingUsers(false) }
  }

  const header = scope === "admin" && <PageHeader title={t("admin.notifications")} onRefresh={() => void refreshPage()} refreshing={loading || refreshing} refreshDisabled={busy || uploading} />
  if (loading) return <>{header}<div role="status" aria-label="加载中" className="h-20 animate-pulse rounded-control bg-muted" /></>
  if (error) return <>{header}<p role="alert" className="text-sm text-destructive">{error}</p></>

  return <>{header}<div className="grid min-w-0 gap-5 md:grid-cols-[minmax(18rem,0.65fr)_minmax(0,1.35fr)]">
    <section className="min-w-0 space-y-3" aria-label="通知历史">
      <div className="flex items-center justify-between gap-2"><h3 className="font-semibold">通知</h3><Button type="button" variant="outline" onClick={() => select(null)} disabled={busy || uploading || refreshing}>新建</Button></div>
      <ul className="max-h-[32rem] overflow-auto rounded-control border border-border-subtle md:max-h-[calc(100dvh-17rem)]">
        {items.map(item => <li key={item.id}>
          <button type="button" onClick={() => select(item)} disabled={busy || uploading || refreshing}
            className={`w-full min-w-0 border-b border-border-subtle px-3 py-3 text-left last:border-b-0 ${selectedId === item.id ? "bg-primary/10" : "hover:bg-surface-muted"}`}>
            <span className="block truncate text-sm font-medium">{item.title || "无标题通知"}</span>
            <span className="mt-1 block truncate text-xs text-muted-foreground">{item.status === "PUBLISHED" ? "已发布" : item.status === "DRAFT" ? "草稿" : "已撤下"} · {audienceName(item, levels)}
            </span><span className="mt-1 block text-xs text-muted-foreground">{[item.show_as_popup && "网站弹窗", (item.show_in_messages ?? true) && "消息页"].filter(Boolean).join("、")}</span>
            <span className="mt-1 block text-xs text-muted-foreground">{item.published_at ? formatDateTime(item.published_at) : "发布时间未知"}</span>
          </button>
        </li>)}
        {!items.length && <li className="p-4 text-sm text-muted-foreground">暂无通知</li>}
      </ul>
    </section>

    <form onSubmit={event => { event.preventDefault(); void save(false) }} className="min-w-0">
      <fieldset disabled={busy || refreshing} className="min-w-0 space-y-4">
        <legend className="sr-only">编辑通知</legend>
        <label className="block space-y-1 text-sm"><span>标题（可选）</span><Input maxLength={200} value={title} onChange={event => setTitle(event.target.value)} /></label>
        <div className="min-w-0 space-y-1 text-sm" inert={refreshing}><label htmlFor="notification-body">正文</label><MarkdownEditor
          key={selectedId || "new"} id="notification-body" maxLength={100000} value={body} onChange={setBody}
          onUploadingChange={next => { setUploading(next); onUploadingChange?.(next) }}
          uploadImage={scope === "admin" && audience === "ALL" ? file => uploadAdminImage(file, locale).then(result => result.url) : undefined}
          renderMediaPicker={scope === "admin" ? props => <MediaPicker disabled={props.disabled} onOpen={props.onOpen}
            onSelect={item => { if (item.url) props.onSelect({ name: item.name, url: item.url }) }} /> : undefined} />
          {audience !== "ALL" && <p className="text-xs text-muted-foreground">受限通知可选用已公开的商品素材或站外图片；新上传图片会公开访问。</p>}
        </div>
        <fieldset className="space-y-2">
          <legend className="text-sm font-medium">展示方式</legend>
          <div className="flex flex-wrap gap-x-5 gap-y-2 text-sm">
            <label className="inline-flex min-h-11 items-center gap-2"><input type="checkbox" checked={showAsPopup} onChange={event => setShowAsPopup(event.target.checked)} />网站弹窗公告</label>
            <label className="inline-flex min-h-11 items-center gap-2"><input type="checkbox" checked={showInMessages} onChange={event => setShowInMessages(event.target.checked)} />消息页通知</label>
          </div>
        </fieldset>
        {showAsPopup && <fieldset className="space-y-2">
          <legend className="text-sm font-medium">弹窗频率</legend>
          <div className="flex flex-wrap gap-x-5 gap-y-2 text-sm">
            {([["ONCE", "仅弹出一次"], ["SESSION", "每次重新访问商城时弹出"], ["DAILY", "每天弹出一次"]] as const).map(([value, label]) => <label key={value} className="inline-flex min-h-11 items-center gap-2">
              <input type="radio" name="notification-frequency" checked={popupFrequency === value} onChange={() => setPopupFrequency(value)} />{label}
            </label>)}
          </div>
        </fieldset>}
        <fieldset className="space-y-2">
          <legend className="text-sm font-medium">可见范围</legend>
          <div className="flex flex-wrap gap-x-5 gap-y-2 text-sm">
            <label className="inline-flex min-h-11 items-center gap-2"><input type="radio" name="notification-audience" checked={audience === "ALL"} onChange={() => { setAudience("ALL"); setIncludeGuests(false); setAudienceLevels([]); setAudienceUsers([]) }} />所有人（含游客）</label>
            <label className="inline-flex min-h-11 items-center gap-2"><input type="radio" name="notification-audience" checked={audience === "LOGGED_IN"} onChange={() => { setAudience("LOGGED_IN"); setIncludeGuests(false); setAudienceLevels([]); setAudienceUsers([]) }} />所有已登录用户</label>
            {scope === "admin" && <label className="inline-flex min-h-11 items-center gap-2"><input type="radio" name="notification-audience" checked={audience === "USERS"} onChange={() => { setAudience("USERS"); setIncludeGuests(false); setAudienceLevels([]) }} />指定用户</label>}
            <label className="inline-flex min-h-11 items-center gap-2"><input type="radio" name="notification-audience" checked={audience === "LEVELS"} onChange={() => { setAudience("LEVELS"); setAudienceUsers([]) }} />指定等级</label>
          </div>
          {audience === "USERS" && scope === "admin" && <div className="space-y-2 rounded-control border border-border-subtle p-3">
            <div className="flex gap-2"><Input aria-label="搜索通知用户" placeholder="用户名 / 用户 ID" value={userSearch} onChange={event => setUserSearch(event.target.value)} onKeyDown={event => { if (event.key === "Enter") { event.preventDefault(); void searchUsers() } }} /><Button type="button" variant="outline" disabled={searchingUsers || !userSearch.trim()} onClick={() => void searchUsers()}>{searchingUsers ? "搜索中…" : "搜索"}</Button></div>
            <ul className="max-h-48 overflow-auto">{userResults.map(user => <li key={user.id}><label className="flex min-h-11 items-center gap-2 text-sm"><input type="checkbox" checked={audienceUsers.includes(user.id)} onChange={event => setAudienceUsers(current => event.target.checked ? [...current, user.id] : current.filter(id => id !== user.id))} /><span className="min-w-0 break-all">{user.username}<span className="block text-xs text-muted-foreground">{user.id}</span></span></label></li>)}</ul>
            <ul className="space-y-1">{audienceUsers.map(id => <li key={id} className="flex items-center justify-between gap-2 text-xs"><span className="min-w-0 break-all">{userResults.find(user => user.id === id)?.username ?? id}</span><Button type="button" variant="ghost" size="sm" aria-label={`移除用户 ${id}`} onClick={() => setAudienceUsers(current => current.filter(value => value !== id))}>移除</Button></li>)}</ul>
          </div>}
          {audience === "LEVELS" && <div className="grid gap-x-4 gap-y-1 rounded-control border border-border-subtle p-3 sm:grid-cols-2">
            <label className="col-span-full inline-flex min-h-11 items-center gap-2 text-sm"><input type="checkbox" checked={includeGuests} onChange={event => setIncludeGuests(event.target.checked)} />游客（未登录）</label>
            {levels.map(level => <label key={level.id} className="inline-flex min-h-10 min-w-0 items-center gap-2 text-sm">
              <input type="checkbox" checked={audienceLevels.includes(level.id)} onChange={event => setAudienceLevels(current => event.target.checked ? [...current, level.id] : current.filter(id => id !== level.id))} />
              <span className="min-w-0 break-words">{level.name}</span>
            </label>)}
            {!levels.length && <p className="text-sm text-muted-foreground">没有可用等级</p>}
          </div>}
        </fieldset>
        <div className="flex flex-wrap gap-2 border-t border-border-subtle pt-4">
          <Button type="button" variant={selected?.status === "PUBLISHED" ? "default" : "outline"} disabled={busy || uploading || !dirty || !body.trim()} onClick={() => void save(false)}>{busy ? "保存中…" : selected?.status === "PUBLISHED" ? "保存修改" : "保存草稿"}</Button>
          {(!selected || selected.status === "DRAFT") && <Button type="button" disabled={busy || uploading || !body.trim() || (!selected && !dirty)} onClick={() => void save(true)}>{busy ? "处理中…" : selected ? "保存并发布" : "直接发布"}</Button>}
          {selected?.status === "PUBLISHED" && dirty && <span className="self-center text-xs text-muted-foreground">保存修改不会改变发布时间和已读状态</span>}
          {selected?.status === "PUBLISHED" && <Button type="button" variant="outline" disabled={busy || dirty}
            onClick={() => { if (window.confirm("撤下这条通知？")) void change(() => announcementApi.manage(scope).withdraw(selected.id), "通知已撤下") }}>撤下</Button>}
        </div>
      </fieldset>
    </form>
  </div></>
}
