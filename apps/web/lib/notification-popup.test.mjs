import assert from "node:assert/strict"
import test from "node:test"
import { popupReceiptKey, popupRouteAllowed } from "./notification-popup.ts"

const notice = { id: "notice", publish_version: 1, popup_frequency: "SESSION", popup_period: "SESSION" }
test("session receipts isolate account, guest and site, but survive level and route changes", () => {
  const first = popupReceiptKey("shop:user:a:level:one", notice)
  assert.equal(first, popupReceiptKey("shop:user:a:level:two", notice))
  for (const viewer of ["shop:user:b:level:one", "sub:user:a:level:one", "shop:guest:token"]) assert.notEqual(first, popupReceiptKey(viewer, notice))
  assert.notEqual(first, popupReceiptKey("shop:user:a:level:one", { ...notice, publish_version: 2 }))
})
test("daily receipts use the server supplied business date", () => {
  const viewer = "shop:guest:token"
  assert.notEqual(popupReceiptKey(viewer, { ...notice, popup_frequency: "DAILY", popup_period: "2026-11-29" }), popupReceiptKey(viewer, { ...notice, popup_frequency: "DAILY", popup_period: "2026-11-30" }))
})
test("announcements wait while customers sign in, pay, manage orders or contact support", () => {
  for (const path of ["/", "/my", "/products/one", "/categories/one", "/messages/announcements/one"]) assert.equal(popupRouteAllowed(path), true, path)
  for (const path of ["/login", "/register", "/pay", "/payment/result", "/my/orders", "/orders/one", "/messages", "/messages/support", "/admin/notifications", "/subsite/notifications"]) assert.equal(popupRouteAllowed(path), false, path)
})
