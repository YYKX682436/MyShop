import {
  CreditCard,
  Wallet,
  Bell,
  FolderTree,
  KeyRound,
  Images,
  LayoutDashboard,
  Package,
  ScrollText,
  Truck,
  Settings,
  ShieldAlert,
  ShieldCheck,
  ClipboardList,
  MessageCircle,
  Users,
  Store,
  type LucideIcon,
} from "lucide-react"
import type { TranslationKey } from "./i18n"

export interface AdminNavItem {
  labelKey: TranslationKey
  href: string
  icon: LucideIcon
  superAdminOnly?: boolean
  attention?: "orders" | "support" | "suppliers" | "products" | "withdrawals"
}

interface AdminNavGroup {
  labelKey: TranslationKey
  items: AdminNavItem[]
}

export const adminNavGroups: AdminNavGroup[] = [
  {
    labelKey: "admin.navOverview",
    items: [{ labelKey: "admin.dashboard", href: "/admin/dashboard", icon: LayoutDashboard }],
  },
  {
    labelKey: "admin.navProductsInventory",
    items: [
      { labelKey: "admin.products", href: "/admin/products", icon: Package, attention: "products" },
      { labelKey: "admin.categories", href: "/admin/categories", icon: FolderTree },
      { labelKey: "admin.suppliers", href: "/admin/suppliers", icon: Truck, attention: "suppliers" },
      { labelKey: "admin.cardKeys", href: "/admin/card-keys", icon: KeyRound },
    ],
  },
  {
    labelKey: "admin.navTransactions",
    items: [
      { labelKey: "admin.orders", href: "/admin/orders", icon: ClipboardList, attention: "orders" },
      { labelKey: "admin.withdrawals", href: "/admin/withdrawals", icon: Wallet, attention: "withdrawals" },
      { labelKey: "admin.payment", href: "/admin/payment-channels", icon: CreditCard },
    ],
  },
  {
    labelKey: "admin.navMessages",
    items: [
      { labelKey: "admin.supportMessages", href: "/admin/support", icon: MessageCircle, attention: "support" },
      { labelKey: "admin.notifications", href: "/admin/notifications", icon: Bell },
    ],
  },
  {
    labelKey: "admin.navCustomers",
    items: [
      { labelKey: "admin.users", href: "/admin/users", icon: Users },
      { labelKey: "admin.userLevels", href: "/admin/user-levels", icon: ShieldCheck },
      { labelKey: "admin.subsites", href: "/admin/subsites", icon: Store },
    ],
  },
  {
    labelKey: "admin.navSecurityAudit",
    items: [
      { labelKey: "admin.risk", href: "/admin/risk", icon: ShieldAlert },
      { labelKey: "admin.logs", href: "/admin/operation-logs", icon: ScrollText },
    ],
  },
  {
    labelKey: "admin.navSystem",
    items: [
      { labelKey: "admin.siteConfig", href: "/admin/site-config", icon: Settings },
      { labelKey: "admin.media", href: "/admin/media", icon: Images },
      { labelKey: "admin.administrators", href: "/admin/administrators", icon: ShieldCheck, superAdminOnly: true },
    ],
  },
]

export function getAdminPageLabel(pathname: string): TranslationKey {
  if (pathname === "/admin/products/new") return "admin.addProduct"
  if (/^\/admin\/products\/[^/]+\/edit$/.test(pathname)) return "admin.editProduct"
  if (/^\/admin\/orders\/[^/]+$/.test(pathname)) return "admin.orderWorkspace"
  if (/^\/admin\/users\/[^/]+$/.test(pathname)) return "admin.userDetail"
  return adminNavGroups.flatMap(group => group.items).find(item =>
    pathname === item.href || pathname.startsWith(item.href + "/"),
  )?.labelKey ?? "admin.dashboard"
}
