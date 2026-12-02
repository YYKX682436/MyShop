"use client"

import { AdminPage } from "@/components/admin/shared"
import { NotificationManagement } from "@/components/shared/announcement-management"

export default function AdminNotificationsPage() {
  return <AdminPage className="max-w-none gap-4">
    <NotificationManagement scope="admin" />
  </AdminPage>
}
