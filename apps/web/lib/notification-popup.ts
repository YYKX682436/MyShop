import type { SiteAnnouncement } from "../services/api"

/** A browser visit survives refreshes and route changes, but not a new session. */
export function popupReceiptKey(identity: string, item: SiteAnnouncement) {
  const viewer = identity.replace(/:level:[^:]+$/, "")
  return `myshop:popup:${viewer}:${item.id}:${item.publish_version}:${item.popup_frequency}:${item.popup_period}`
}

export function popupRouteAllowed(pathname: string) {
  return pathname === "/" || /^\/(?:product|products|categories)(?:\/|$)/.test(pathname)
    || pathname === "/my" || pathname.startsWith("/messages/announcements")
}
