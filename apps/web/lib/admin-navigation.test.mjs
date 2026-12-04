import assert from "node:assert/strict"
import test from "node:test"
import { adminNavGroups, getAdminPageLabel } from "./admin-navigation.ts"

test("admin sidebar and page header use the same labels for all workspace pages", () => {
  const items = adminNavGroups.flatMap(group => group.items)
  assert.equal(new Set(items.map(item => item.href)).size, items.length)
  for (const { href, labelKey } of items) assert.equal(getAdminPageLabel(href), labelKey)
  assert.equal(getAdminPageLabel("/admin"), "admin.dashboard")
  assert.equal(getAdminPageLabel("/admin/suppliers"), "admin.suppliers")
  assert.equal(getAdminPageLabel("/admin/subsites"), "admin.subsites")
  assert.equal(getAdminPageLabel("/admin/user-levels"), "admin.userLevels")
  assert.equal(getAdminPageLabel("/admin/withdrawals"), "admin.withdrawals")
  const transactions = adminNavGroups.find(group => group.labelKey === "admin.navTransactions")
  assert.equal(transactions.items.find(item => item.href === "/admin/withdrawals").attention, "withdrawals")
})

test("admin detail routes keep their specific header labels", () => {
  assert.equal(getAdminPageLabel("/admin/orders/example"), "admin.orderWorkspace")
  assert.equal(getAdminPageLabel("/admin/users/example"), "admin.userDetail")
  assert.equal(getAdminPageLabel("/admin/products/new"), "admin.addProduct")
  assert.equal(getAdminPageLabel("/admin/products/example/edit"), "admin.editProduct")
})
