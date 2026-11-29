import assert from "node:assert/strict"
import { execFileSync } from "node:child_process"
import { existsSync, mkdirSync } from "node:fs"
import { randomUUID } from "node:crypto"
import { chromium } from "playwright"

// Real API/UI acceptance. Never run this fixture against a customer database.
const base = new URL(process.env.BASE_URL ?? "http://127.0.0.1:3019")
const database = process.env.MYSHOP_TEST_PSQL_URL
if (!["localhost", "127.0.0.1"].includes(base.hostname) || !/^postgresql:\/\/myshop_test@127\.0\.0\.1:\d+\/myshop_test_[a-z0-9_]+$/.test(database ?? "")) throw new Error("Disposable loopback MyShop and myshop_test_* PostgreSQL required")
const account = process.env.MYSHOP_TEST_ADMIN
const password = process.env.MYSHOP_TEST_PASSWORD
if (!account || !password) throw new Error("Isolated administrator credentials required")
const sql = statement => execFileSync("psql", [database, "-X", "-v", "ON_ERROR_STOP=1", "-At", "-c", statement], { encoding: "utf8" }).trim()
const screenshotDir = process.env.MYSHOP_SCREENSHOT_DIR
if (screenshotDir) mkdirSync(screenshotDir, { recursive: true })
const chrome = "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
const browser = await chromium.launch({ headless: true, executablePath: process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE_PATH ?? (existsSync(chrome) ? chrome : undefined) })
const contexts = []
const notices = []
const fixture = `notice-${Date.now()}`
const buyer = randomUUID(), other = randomUUID()
const userNames = [`${fixture}-a`, `${fixture}-b`]
const errors = []
async function context(viewport = { width: 1440, height: 1000 }) {
  const result = await browser.newContext({ viewport, ...(viewport.width < 500 ? { isMobile: true, hasTouch: true, userAgent: "Mozilla/5.0 (Linux; Android 14; wv) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36" } : {}) })
  contexts.push(result)
  return result
}
async function api(ctx, path, data, method = "POST", headers = {}) {
  const cookies = await ctx.cookies(base.origin)
  const csrf = cookies.find(cookie => cookie.name === "myshop_csrf")?.value
  let res
  for (let attempt = 0; attempt < 4; attempt++) {
    res = await ctx.request.fetch(new URL(`/api${path}`, base).href, { method, ...(data === undefined ? {} : { data }), headers: { ...(csrf ? { "X-CSRF-Token": csrf } : {}), ...headers } })
    if (res.status() !== 429 || attempt === 3) break
    await new Promise(resolve => setTimeout(resolve, Math.min(60, Number(res.headers()["retry-after"] ?? 1)) * 1000))
  }
  const body = await res.json()
  assert.equal(res.status(), 200, `${path}: ${JSON.stringify(body)}`)
  assert.equal(body.code, 0, `${path}: ${JSON.stringify(body)}`)
  return body.data
}
const login = (ctx, name) => api(ctx, "/auth/login", { account: name, password })
const read = (ctx, path, headers) => api(ctx, path, undefined, "GET", headers)
const freshPage = async ctx => {
  const page = await ctx.newPage()
  page.on("pageerror", error => errors.push(error.message))
  page.on("response", response => { if (response.status() === 429) console.log("RATE_LIMIT", new URL(response.url()).pathname) })
  return page
}
const popup = page => page.locator("[data-notification-popup]")
const closed = page => page.waitForFunction(() => !document.querySelector("[data-notification-popup]"))
async function shot(page, name) { if (screenshotDir) { await page.waitForTimeout(350); await page.screenshot({ animations: "disabled", style: "[data-sonner-toaster], nextjs-portal { visibility: hidden !important; }", path: `${screenshotDir}/${name}.png`, fullPage: true }) } }
let admin
try {
  // Use the test admin's BCrypt hash without reading or printing it.
  for (const [index, id] of [buyer, other].entries()) sql(`INSERT INTO users(id,username,email,password_hash,role,user_no,user_level_id) SELECT '${id}','${userNames[index]}','${userNames[index]}@example.test',password_hash,'USER',910001+${index},(SELECT id FROM user_levels WHERE is_default LIMIT 1) FROM users WHERE username='${account}'`)
  admin = await context()
  await login(admin, account)
  console.log("PASS: isolated fixtures and admin login")
  const adminPage = await freshPage(admin)
  await adminPage.goto(new URL("/admin/notifications", base).href)
  await adminPage.getByRole("heading", { name: "通知管理", exact: true }).waitFor()
  await adminPage.getByLabel("消息页通知", { exact: true }).waitFor()
  assert.equal(await adminPage.getByLabel("消息页通知", { exact: true }).isChecked(), true)
  assert.equal(await adminPage.getByLabel("网站弹窗公告", { exact: true }).isChecked(), false)
  await adminPage.getByLabel("网站弹窗公告", { exact: true }).check()
  assert.equal(await adminPage.getByLabel("仅弹出一次", { exact: true }).isChecked(), true)
  await adminPage.getByLabel("指定用户", { exact: true }).check()
  await adminPage.getByLabel("搜索通知用户").fill(buyer)
  await adminPage.getByRole("button", { name: "搜索", exact: true }).click()
  await adminPage.getByRole("checkbox", { name: new RegExp(userNames[0]) }).check()
  // Actual editor save, re-open and dirty-channel state.
  await adminPage.getByLabel("标题（可选）").fill(`${fixture} 编辑器`)
  const editor = adminPage.getByRole("textbox", { name: "Markdown 编辑器", exact: true })
  await editor.fill("通知编辑器验收正文")
  await adminPage.getByRole("button", { name: "保存草稿", exact: true }).click()
  await adminPage.getByText("草稿已保存", { exact: true }).waitFor()
  const managed = await read(admin, "/admin/announcements")
  const created = managed.announcements.find(item => item.title === `${fixture} 编辑器`)
  assert.ok(created); notices.push(created.id)
  assert.deepEqual(created.audience_user_ids, [buyer])
  assert.equal(created.show_as_popup, true)
  await adminPage.getByLabel("每天弹出一次", { exact: true }).check()
  assert.equal(await adminPage.getByRole("button", { name: "保存草稿", exact: true }).isEnabled(), true)
  await adminPage.getByRole("button", { name: "保存草稿", exact: true }).click()
  await adminPage.getByText("草稿已保存", { exact: true }).waitFor()
  console.log("PASS: editor channels, audience search and persistence")
  await shot(adminPage, "notification-admin-desktop")
  await adminPage.setViewportSize({ width: 390, height: 844 })
  await shot(adminPage, "notification-admin-mobile")
  assert.equal(await adminPage.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1), true)
  await adminPage.goto(new URL("/admin/site-config", base).href)
  await adminPage.getByRole("tab", { name: "基本信息", exact: true }).waitFor()
  assert.equal(await adminPage.getByRole("tab", { name: "通知管理" }).count(), 0)
  await adminPage.setViewportSize({ width: 1440, height: 1000 })
  await adminPage.locator('[data-sidebar="group-label"]').first().waitFor()
  const groupLabels = await adminPage.locator('[data-sidebar="group-label"]').allTextContents()
  assert.deepEqual(groupLabels, ["总览", "商品与库存", "订单与支付", "消息与通知", "用户与分站", "安全与审计", "系统管理"])
  // Only the existing summary request supplies attention; make the badge observable without contacting a customer.
  await adminPage.route("**/api/admin/attention-summary", route => route.fulfill({ json: { code: 0, data: { orders_total: 0, support_total: 7, supplier_needs_attention: 0, low_stock_products: 0 } } }))
  await adminPage.reload()
  await adminPage.getByRole("link", { name: /客服消息.*7/ }).waitFor()
  await shot(adminPage, "notification-sidebar")

  async function create(title, frequency, messages, audience = "ALL", users = []) {
    const result = await api(admin, "/admin/announcements", { requestKey: randomUUID(), title, body: `## 商城通知\n\n![通知图片](${base.origin}/default-icon.svg)\n\n` + "请查看本次通知的完整内容。\n\n".repeat(35), audienceType: audience, audienceLevelIds: [], audienceUserIds: users, showInMessages: messages, showAsPopup: true, popupFrequency: frequency, publish: true })
    notices.push(result.id); return result.id
  }
  const once = await create(`${fixture} 一次`, "ONCE", true)
  const session = await create(`${fixture} 会话`, "SESSION", false)
  const daily = await create(`${fixture} 每天`, "DAILY", false)
  await adminPage.close()
  const guest = await context({ width: 390, height: 844 })
  const guestPage = await freshPage(guest)
  await guestPage.goto(base.href)
  await popup(guestPage).getByRole("heading", { name: `${fixture} 每天`, exact: true }).waitFor()
  await shot(guestPage, "notification-popup-mobile")
  await guestPage.setViewportSize({ width: 980, height: 1100 })
  await shot(guestPage, "notification-popup-desktop-mode")
  assert.equal(await popup(guestPage).evaluate(element => element.getBoundingClientRect().right <= innerWidth && element.getBoundingClientRect().bottom <= innerHeight), true)
  await guestPage.setViewportSize({ width: 390, height: 844 })
  // Another critical modal takes priority, without recording this popup as closed.
  await guestPage.evaluate(() => { const dialog = document.createElement("div"); dialog.id = "critical-modal-fixture"; dialog.setAttribute("role", "alertdialog"); document.body.append(dialog) })
  await closed(guestPage)
  await guestPage.evaluate(() => document.getElementById("critical-modal-fixture").remove())
  await popup(guestPage).getByRole("heading", { name: `${fixture} 每天`, exact: true }).waitFor()

  const image = popup(guestPage).getByRole("img", { name: "通知图片", exact: true })
  assert.equal(await image.evaluate(element => element.getBoundingClientRect().width <= innerWidth - 24), true)
  await image.click()
  await guestPage.locator(".product-image-viewer").waitFor()
  await guestPage.keyboard.press("Escape")
  await guestPage.locator(".product-image-viewer").waitFor({ state: "hidden" })
  await popup(guestPage).getByRole("heading", { name: `${fixture} 每天`, exact: true }).waitFor()
  assert.equal(await popup(guestPage).evaluate(element => element.getBoundingClientRect().bottom <= innerHeight && element.getBoundingClientRect().left >= 0), true)
  assert.equal(await popup(guestPage).locator(".overflow-y-auto").evaluate(element => element.scrollHeight > element.clientHeight), true)
  await guestPage.waitForTimeout(1100)
  await popup(guestPage).getByRole("button", { name: "关闭", exact: true }).click()
  await popup(guestPage).getByRole("heading", { name: `${fixture} 会话`, exact: true }).waitFor()
  await guestPage.waitForTimeout(1100)
  await guestPage.keyboard.press("Escape")
  await popup(guestPage).getByRole("heading", { name: `${fixture} 一次`, exact: true }).waitFor()
  await guestPage.waitForTimeout(1100)
  await popup(guestPage).getByRole("button", { name: "关闭", exact: true }).click()
  await closed(guestPage)
  await guestPage.reload(); await guestPage.waitForTimeout(600)
  assert.equal(await popup(guestPage).count(), 0)
  // Navigate using the real store navigation, preserving the same browser session.
  await guestPage.getByRole("link", { name: "我的", exact: true }).first().click()
  await guestPage.waitForURL(url => url.pathname === "/my")
  assert.equal(await popup(guestPage).count(), 0)
  const guestToken = await guestPage.evaluate(() => localStorage.getItem("session_token"))
  const guestSummary = await read(guest, "/announcements/summary", { "X-Session-Token": guestToken })
  assert.equal(guestSummary.unread, 1)
  assert.equal(guestSummary.latest.id, once)
  await guestPage.close()
  console.log("PASS: guest frequencies, image viewer, refresh/routes and unread independence")
  // A new browser session keeps the guest identity but gets SESSION again.
  const revisit = await context()
  await revisit.addInitScript(token => localStorage.setItem("session_token", token), guestToken)
  const revisitPage = await freshPage(revisit)
  await revisitPage.goto(base.href)
  await popup(revisitPage).getByRole("heading", { name: `${fixture} 会话`, exact: true }).waitFor()
  await api(admin, `/admin/announcements/${session}/withdraw`, {})
  await revisitPage.evaluate(() => window.dispatchEvent(new Event("myshop:messages-changed")))
  await closed(revisitPage)
  await api(admin, `/admin/announcements/${daily}/withdraw`, {})
  await revisitPage.close()
  console.log("PASS: new browser visit and live withdrawal")
  // The same account on separate browser contexts shares ONCE completion.
  const deviceOne = await context(), deviceTwo = await context()
  await login(deviceOne, userNames[0]); await login(deviceTwo, userNames[0])
  const accountPage = await freshPage(deviceOne)
  await accountPage.goto(base.href)
  await popup(accountPage).getByRole("heading", { name: `${fixture} 一次`, exact: true }).waitFor()
  await shot(accountPage, "notification-popup-desktop")
  await popup(accountPage).getByRole("button", { name: "关闭", exact: true }).click(); await closed(accountPage)
  assert.equal((await read(deviceTwo, "/announcements/popups")).length, 0)
  assert.equal((await read(deviceTwo, "/announcements/summary")).unread, 1)
  // Direct endpoint access cannot reveal another audience's body or create its receipts.
  const privateId = await create(`${fixture} 指定用户`, "ONCE", true, "USERS", [buyer])
  const stranger = await context(); await login(stranger, userNames[1])
  assert.equal((await read(stranger, "/announcements/popups")).some(item => item.id === privateId), false)
  for (const [path, method, data] of [[`/announcements/${privateId}`, "GET"], [`/announcements/${privateId}/read`, "POST", { version: 1 }], [`/announcements/${privateId}/popup-close`, "POST", { version: 1, frequency: "ONCE", period: "ONCE" }]]) {
    const csrf = (await stranger.cookies()).find(cookie => cookie.name === "myshop_csrf")?.value
    const response = await stranger.request.fetch(new URL(`/api${path}`, base).href, { method, data, headers: { "X-CSRF-Token": csrf ?? "" } })
    assert.ok([400, 403, 404].includes(response.status()), path)
    const body = await response.json(); assert.notEqual(body.code, 0, path); assert.equal(body.data?.body, undefined)
  }
  await accountPage.evaluate(() => window.dispatchEvent(new Event("myshop:messages-changed")))
  await popup(accountPage).getByRole("heading", { name: `${fixture} 指定用户`, exact: true }).waitFor()
  // A cookie/account change causes the identity mismatch filter to invalidate all cached content.
  await login(deviceOne, userNames[1])
  await accountPage.evaluate(() => window.dispatchEvent(new Event("myshop:messages-changed")))
  await popup(accountPage).getByRole("heading", { name: `${fixture} 指定用户`, exact: true }).waitFor({ state: "hidden" })
  await popup(accountPage).getByRole("heading", { name: `${fixture} 一次`, exact: true }).waitFor()
  assert.equal(await accountPage.getByText(`${fixture} 指定用户`, { exact: true }).count(), 0)
  assert.deepEqual(errors, [])
  console.log("PASS: desktop/mobile editor, search by UUID, dirty fields, navigation, attention badge, three frequencies, session refresh/routes, withdrawal, shared account receipts, unread independence, API authorization and account-switch invalidation")
} catch (error) {
  for (const [index, ctx] of contexts.entries()) for (const [pageIndex, page] of ctx.pages().entries()) {
    await shot(page, `failure-${index}-${pageIndex}`).catch(() => {})
  }
  throw error
} finally {
  // Fixtures never survive this test, including failed UI runs.
  if (notices.length) {
    const ids = notices.map(id => `'${id}'`).join(",")
    sql(`DELETE FROM site_announcement_popup_receipts WHERE announcement_id IN (${ids}); DELETE FROM site_announcement_reads WHERE announcement_id IN (${ids}); DELETE FROM media_references WHERE owner_type='ANNOUNCEMENT' AND owner_id IN (${ids}); DELETE FROM site_announcements WHERE id IN (${ids});`)
  }
  sql(`DELETE FROM auth_sessions WHERE user_id IN ('${buyer}','${other}'); DELETE FROM users WHERE id IN ('${buyer}','${other}');`)
  await browser.close()
}
