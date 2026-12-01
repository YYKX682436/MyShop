import assert from "node:assert/strict"
import { existsSync } from "node:fs"
import { chromium } from "playwright"

// All API responses below are fixtures; this test never contacts a supplier.
const base = new URL(process.env.BASE_URL ?? "http://127.0.0.1:3012")
if (!["localhost", "127.0.0.1"].includes(base.hostname)) throw new Error("Local web server required")
const chrome = "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
const browser = await chromium.launch({ headless: true, executablePath: existsSync(chrome) ? chrome : undefined })
const page = await browser.newPage({ viewport: { width: 1440, height: 900 }, permissions: ["clipboard-read", "clipboard-write"] })
page.setDefaultTimeout(8000)
let accounts = [
  { id: "account-2", name: "停用货源", provider_type: "FIXTURE", base_url: "https://disabled.example", app_id: "standby", enabled: false, secret_mask: "••••••••" },
  { id: "account-3", name: "异常货源", provider_type: "KAYIXIN", base_url: "https://unavailable.example", app_id: "backup", enabled: true, secret_mask: "••••••••" },
]
let mappings = []
let listReads = 0
let editsPreservedSecret = false
let presentationPosts = 0, bindingPosts = []
const testedAccounts = []
let releaseBalance
const delayedBalance = new Promise(resolve => { releaseBalance = resolve })
const ok = data => ({ status: 200, contentType: "application/json", body: JSON.stringify({ code: 0, message: "Success", data }) })
const summary = { id: "31397", name: "本地模拟测试商品", goods_type: 1, status: 1, sku_type: 0, cost: "0.01000000" }
const item = { ...summary, multiple: 1, min_quantity: 1, max_quantity: 1, skus: [{ id: "", name: "", group: "", cost: "0.01000000", stock: 12, status: 1 }], snapshot: {} }
const multiSummary = { id: "31396", name: "模拟多规格商品", goods_type: 1, status: 1, sku_type: 2, cost: "0.02000000" }
const summaries = [summary, multiSummary, ...Array.from({ length: 24 }, (_, i) => ({ ...summary, id: String(40000 + i), name: `模拟商品 ${i + 1}` }))]
const callback = "https://fixture.example/api/supplier/goods/notify/account-1"
const businessError = "供应商业务请求失败（代码 1001）：余额不足"
const multiItem = { ...multiSummary, multiple: 1, min_quantity: 1, max_quantity: 10, skus: [
  { id: "A", name: "上游月卡", group: "", cost: "0.02", stock: 10, status: 1 },
  { id: "B", name: "上游季卡", group: "", cost: "0.03", stock: 10, status: 1 },
], snapshot: {} }
const local = { id: "manual-product", product_no: 100, title: "我的会员商品", spec_enabled: true, specs: [
  { id: "month", name: "月卡", is_deleted: 0 }, { id: "quarter", name: "季卡", is_deleted: 0 }, { id: "year", name: "年卡", is_deleted: 0 },
] }

try {
  await page.route("**/api/**", async route => {
    const url = new URL(route.request().url())
    const path = url.pathname
    const method = route.request().method()
    if (path === "/api/user/profile") return route.fulfill(ok({ id: "local-admin", username: "admin", role: "SUPER_ADMIN", balance: 0 }))
    if (path === "/api/site/config") return route.fulfill(ok({}))
    if (path === "/api/admin/attention-summary") return route.fulfill(ok({ after_sale_needs_attention: 0, total: 0 }))
    if (path === "/api/admin/categories") return route.fulfill(ok([{ id: "local-category", name: "本地分类", parent_id: null, children: [] }]))
    if (path === "/api/admin/products" && method === "GET") return route.fulfill(ok({ list: [local], total: 1, page: 1, page_size: 30 }))
    if (path === "/api/admin/products/manual-product") return route.fulfill(ok(local))
    if (path === "/api/admin/suppliers/products/manual-product/mappings") return route.fulfill(ok(mappings.filter(row => row.product_id === local.id)))
    if (path === "/api/admin/suppliers" && method === "GET") return route.fulfill(ok(accounts))
    if (path === "/api/admin/suppliers" && method === "POST") {
      const body = route.request().postDataJSON()
      const primary = { id: "account-1", name: body.name, provider_type: body.provider_type, base_url: body.base_url, app_id: body.app_id, enabled: true, secret_mask: "••••••••", goods_callback_url: callback }
      accounts = [primary, ...accounts]
      return route.fulfill(ok(accounts[0]))
    }
    if (path === "/api/admin/suppliers/account-1" && method === "PUT") {
      const body = route.request().postDataJSON(); editsPreservedSecret = body.secret === ""
      accounts[0] = { ...accounts[0], name: body.name }; return route.fulfill(ok(accounts[0]))
    }
    if (path === "/api/admin/suppliers/account-1/status") { assert.equal(route.request().postDataJSON().confirmed, true); accounts[0].enabled = route.request().postDataJSON().enabled; return route.fulfill(ok(null)) }
    if (path.endsWith("/test")) {
      const id = path.split("/").at(-2)
      testedAccounts.push(id)
      if (id === "account-3") {
        if (testedAccounts.filter(account => account === id).length === 1) {
          return route.fulfill({ status: 400, contentType: "application/json", body: JSON.stringify({ code: 10001, message: businessError }) })
        }
        await delayedBalance
        return route.fulfill(ok({ balance: "99.00" }))
      }
      return route.fulfill(ok({ balance: "10.00" }))
    }
    if (path.endsWith("/categories")) return route.fulfill(ok([{ id: "7", name: "上游分类", children: [] }]))
    if (path.endsWith("/mappings")) return route.fulfill(ok(path.includes("/account-1/") ? mappings : []))
    if (path === "/api/admin/suppliers/account-1/goods") { listReads++; return route.fulfill(ok({ items: summaries, reported_count: 50, reported_pages: 1 })) }
    if (path === "/api/admin/suppliers/account-1/goods/31397" && method === "GET") return route.fulfill(ok(item))
    if (path === "/api/admin/suppliers/account-1/goods/31396" && method === "GET") return route.fulfill(ok(multiItem))
    if (path === "/api/admin/suppliers/account-1/goods/31397/import") {
      assert.equal(route.request().postDataJSON().category_id, "local-category")
      const created = mappings.length === 0
      mappings = [{ id: "mapping-1", account_id: "account-1", remote_goods_id: "31397", remote_sku: "", product_id: "local-product", goods_type: 1, sku_type: 0, cost: "0.01000000", stock: 12, goods_status: 1, sku_status: 1, multiple: 1, min_quantity: 1, max_quantity: 100, available_quantity: 12, stock_state: "SYNC_FAILED", sync_error: "BUSINESS", last_synced_at: "2026-11-20 14:00:00", last_attempt_at: "2026-11-20 14:00:00" }]
      return route.fulfill(ok({ product_id: "local-product", created }))
    }
    if (path === "/api/admin/suppliers/account-1/goods/31397/sync") { Object.assign(mappings[0], { stock: 8, available_quantity: 8, cost: "0.02000000", stock_state: "AVAILABLE", sync_error: null }); return route.fulfill(ok(null)) }
    if (path === "/api/admin/suppliers/account-1/goods/31397/presentation") { assert.equal(route.request().postDataJSON().confirmed, true); presentationPosts++; return route.fulfill(ok(null)) }
    if (path.endsWith("/bind") && method === "POST") {
      const body = route.request().postDataJSON(); const goodsId = path.split("/").at(-2)
      bindingPosts.push({ ...body, goodsId })
      assert.equal(body.confirmed, true)
      if (goodsId === "31397") {
        assert.equal(body.move_confirmed, true); assert.equal(body.expected_source_mapping_id, "mapping-1")
        assert.equal(body.expected_source_product_id, "local-product"); assert.equal(body.spec_id, "month")
        mappings[0] = { ...mappings[0], product_id: local.id, spec_id: "month" }
      } else {
        assert.equal(body.move_confirmed, false); assert.equal(body.remote_sku, "B"); assert.equal(body.spec_id, "quarter")
        assert.equal(body.expected_source_mapping_id, null); assert.equal(body.expected_target_mapping_id, null)
        mappings.push({ ...mappings[0], id: "mapping-2", remote_goods_id: goodsId, remote_sku: "B", spec_id: "quarter", sku_type: 2 })
      }
      return route.fulfill(ok({ product_id: local.id, created: false }))
    }
    return route.fulfill(ok({}))
  })
  await page.goto(new URL("/admin/suppliers", base).href)
  await page.getByRole("heading", { name: "货源管理" }).waitFor()
  const disabledAccount = page.getByRole("button", { name: /停用货源.*FIXTURE.*已停用.*disabled.example/ })
  await disabledAccount.waitFor()
  await page.getByRole("button", { name: "添加货源" }).click()
  const dialog = page.getByRole("dialog")
  await dialog.getByLabel("名称").fill("模拟货源")
  await dialog.getByLabel("站点地址").fill("https://fixture.example")
  await dialog.getByLabel("客户编号").fill("fixture-id")
  await dialog.getByLabel("API 密钥").fill("fixture-password")
  await dialog.getByRole("button", { name: "保存" }).click()
  const primary = page.getByRole("button", { name: /模拟货源.*卡易信 3.0.*已启用.*fixture.example/ })
  const connectionTest = page.getByRole("button", { name: "测试连接" })
  await primary.waitFor()
  assert.equal(await primary.getAttribute("aria-pressed"), "true")
  await page.getByText("¥10.00", { exact: true }).waitFor()
  assert.deepEqual(testedAccounts, ["account-1"])
  await page.getByRole("button", { name: "复制商品通知地址" }).click()
  assert.equal(await page.evaluate(() => navigator.clipboard.readText()), callback)
  await connectionTest.click()
  await page.getByText("连接成功", { exact: true }).waitFor()
  assert.deepEqual(testedAccounts, ["account-1", "account-1"])
  await disabledAccount.click()
  assert.ok(await connectionTest.isDisabled())
  assert.equal(await page.getByText("¥10.00", { exact: true }).count(), 0)
  await page.getByRole("button", { name: /异常货源/ }).click()
  await page.getByText(businessError, { exact: true }).waitFor()
  assert.deepEqual(testedAccounts, ["account-1", "account-1", "account-3"])
  const slowRequest = page.waitForRequest(request => request.url().endsWith("/account-3/test"))
  await connectionTest.click()
  await slowRequest
  await page.getByText("查询中…", { exact: true }).waitFor()
  await primary.click()
  await page.getByText("¥10.00", { exact: true }).waitFor()
  const slowResponse = page.waitForResponse(response => response.url().endsWith("/account-3/test"))
  releaseBalance()
  await (await slowResponse).finished()
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))))
  assert.equal(await page.getByText("¥99.00", { exact: true }).count(), 0)
  await page.getByRole("button", { name: "编辑", exact: true }).click()
  await dialog.getByLabel("名称").fill("模拟货源已编辑")
  await dialog.getByRole("button", { name: "保存" }).click()
  await page.getByRole("button", { name: /模拟货源已编辑/ }).waitFor()
  assert.ok(editsPreservedSecret)
  await page.getByLabel("商品名称或编号").fill("测试商品")
  await page.getByRole("button", { name: "搜索", exact: true }).click()
  await page.getByRole("button", { name: /本地模拟测试商品/ }).click()
  const upstreamList = page.getByRole("region", { name: "上游商品列表" })
  const detail = page.getByRole("region", { name: "上游商品详情与导入" })
  assert.ok(await upstreamList.evaluate(el => el.scrollHeight > el.clientHeight), "upstream results should scroll within the list")
  assert.ok((await upstreamList.boundingBox()).x < (await detail.boundingBox()).x, "desktop list and details should sit side by side")
  await page.getByLabel("本地分类").selectOption("local-category")
  await page.getByRole("button", { name: "导入商品" }).click()
  const linked = page.getByRole("button", { name: /已关联商品/ })
  const linkedDialog = page.getByRole("dialog", { name: "已关联商品" })
  await page.getByRole("button", { name: /已关联商品 \(1\).*1 项异常/ }).waitFor()
  assert.equal(await page.getByRole("region", { name: "货源商品同步状态" }).count(), 0)
  await linked.click()
  await linkedDialog.getByRole("button", { name: "更换货源" }).click()
  const picker = page.getByRole("dialog", { name: "选择货源" })
  await picker.waitFor()
  await page.keyboard.press("Escape")
  await picker.waitFor({ state: "hidden" })
  await linkedDialog.getByRole("button", { name: "同步库存", exact: true }).click()
  await page.getByText("0.02000000", { exact: false }).waitFor()
  page.once("dialog", modal => { assert.match(modal.message(), /覆盖本地图片/); void modal.accept() })
  await linkedDialog.getByRole("button", { name: "同步商品资料", exact: true }).click()
  await page.getByText("商品资料已同步").waitFor()
  assert.equal(presentationPosts, 1)
  await linkedDialog.getByRole("button", { name: "刷新" }).click()
  await page.keyboard.press("Escape")
  await linkedDialog.waitFor({ state: "hidden" })
  assert.ok(await linked.evaluate(element => document.activeElement === element), "closing the dialog should return focus")
  assert.equal(await linked.innerText(), "已关联商品 (1)")
  await page.getByLabel("覆盖已有").check()
  await page.getByLabel("搜索本地商品").fill("会员")
  await page.getByLabel("搜索本地商品").locator("..").locator("..").getByRole("button", { name: "搜索" }).click()
  await page.getByLabel("本地商品").last().selectOption(local.id)
  await page.getByLabel("本地规格").selectOption("month")
  page.once("dialog", modal => { assert.match(modal.message(), /移动绑定/); void modal.accept() })
  await page.getByRole("button", { name: "确认绑定" }).click()
  await page.getByText("货源绑定已保存").waitFor()
  assert.equal(bindingPosts.length, 1)
  await page.getByRole("button", { name: /模拟多规格商品/ }).click()
  await page.getByLabel("本地规格").selectOption("quarter")
  await page.locator("label").filter({ hasText: "上游规格" }).locator("select").selectOption("B")
  await page.setViewportSize({ width: 390, height: 844 })
  assert.ok((await upstreamList.boundingBox()).y < (await detail.boundingBox()).y, "mobile list and details should stack")
  assert.ok(await page.locator("body").evaluate(el => el.scrollWidth <= window.innerWidth), "mobile binding form must not overflow")
  page.once("dialog", modal => modal.accept())
  await Promise.all([page.waitForResponse(response => response.url().endsWith("/goods/31396/bind")), page.getByRole("button", { name: "确认绑定" }).click()])
  assert.equal(bindingPosts.length, 2)
  await page.setViewportSize({ width: 1440, height: 900 })
  await page.getByRole("button", { name: "加载更多" }).click()
  await page.getByRole("button", { name: /加载更多|加载中…/ }).waitFor({ state: "hidden" })
  assert.equal(listReads, 2)
  assert.equal(await page.getByRole("button", { name: /本地模拟测试商品/ }).count(), 1)
  await detail.getByRole("heading", { name: "模拟多规格商品" }).waitFor()
  page.once("dialog", modal => modal.accept())
  await page.getByRole("button", { name: "停用", exact: true }).click()
  await page.getByRole("button", { name: "启用", exact: true }).waitFor()
  await page.setViewportSize({ width: 390, height: 844 })
  await linked.click()
  const scrollRegion = page.getByRole("region", { name: "货源商品同步状态" })
  await scrollRegion.focus()
  assert.ok(await scrollRegion.evaluate(element => document.activeElement === element), "table scroll region must be keyboard focusable")
  assert.ok(await page.locator("body").evaluate(el => el.scrollWidth <= window.innerWidth), "mobile page must not overflow")
  console.log("Supplier UI: import, source move, selected SKU binding, presentation sync and mobile layout passed")
} finally { releaseBalance(); await browser.close() }
