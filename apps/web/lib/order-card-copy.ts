import type { OrderDeliveryGroup } from "@/types"
import { formatCardContents } from "./card-display"

const storageKey = (orderId: string) => `myshop:order-card-copy:${orderId}`

export function markOrderCardCopy(orderId: string): void {
  try {
    sessionStorage.setItem(storageKey(orderId), "1")
  } catch {
    // The manual copy action also works when session storage is unavailable.
  }
}

export function consumeOrderCardCopy(orderId: string): boolean {
  try {
    const key = storageKey(orderId)
    if (sessionStorage.getItem(key) !== "1") return false
    sessionStorage.removeItem(key)
    return true
  } catch {
    return false
  }
}

export function automaticCardGroups(groups: ReadonlyArray<OrderDeliveryGroup> = []): OrderDeliveryGroup[] {
  return groups.filter(group => group.delivery_type?.toUpperCase() === "AUTO")
}

export function allCardText(groups: ReadonlyArray<OrderDeliveryGroup>): string {
  return formatCardContents(groups.flatMap(group => group.delivery_items))
}

export async function copyCardsOnSubmit(getText: () => Promise<string>): Promise<boolean> {
  try {
    if (typeof ClipboardItem === "undefined" || !navigator.clipboard?.write) return false

    // Start the write during the submit gesture. The delivery response arrives later.
    const data = getText().then(text => {
      if (!text) throw new Error("No delivered cards")
      return new Blob([text], { type: "text/plain" })
    })
    // The write can be denied before the browser reads the item's data.
    void data.catch(() => {})
    await navigator.clipboard.write([new ClipboardItem({ "text/plain": data })])
    return true
  } catch {
    return false
  }
}
