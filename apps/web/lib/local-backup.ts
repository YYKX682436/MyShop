export type BackupStatus = { enabled: boolean; backup_password_configured: boolean }
export type BackupDirectory = FileSystemDirectoryHandle & {
  queryPermission(options: { mode: "readwrite" }): Promise<PermissionState>
  requestPermission(options: { mode: "readwrite" }): Promise<PermissionState>
}
export type DirectoryPicker = (options: { mode: "readwrite"; id: string }) => Promise<BackupDirectory>

export function canExport(status: BackupStatus | null, destinationReady: boolean, busy: boolean) {
  return Boolean(status?.enabled && status.backup_password_configured && destinationReady && !busy)
}

// IndexedDB structured-clones the actual handle. Permission must still be checked each visit.
export async function backupDirectory(userId: string, save?: BackupDirectory): Promise<BackupDirectory | null> {
  const db = await new Promise<IDBDatabase>((resolve, reject) => {
    const open = indexedDB.open("myshop-local-backup", 1)
    open.onupgradeneeded = () => open.result.createObjectStore("directories")
    open.onsuccess = () => resolve(open.result)
    open.onerror = () => reject(open.error)
  })
  try {
    return await new Promise((resolve, reject) => {
      const tx = db.transaction("directories", save ? "readwrite" : "readonly")
      const store = tx.objectStore("directories")
      const request = save ? store.put(save, userId) : store.get(userId)
      tx.oncomplete = () => resolve(save ?? request.result ?? null)
      tx.onabort = () => reject(tx.error)
      tx.onerror = () => reject(tx.error)
    })
  } finally { db.close() }
}

export async function writeBackup(response: Response, directory: BackupDirectory, signal: AbortSignal,
                                  progress: (bytes: number) => void) {
  if (!response.ok) {
    const error = await response.json().catch(() => null)
    throw new Error(error?.message || `HTTP ${response.status}`)
  }
  const name = response.headers.get("Content-Disposition")?.match(/filename="(myshop-backup-\d{8}-\d{6}\.tar\.gz\.enc)"/)?.[1]
  const body = response.body
  let created = false
  try {
    if (!body || !name || !response.headers.get("Content-Type")?.startsWith("application/octet-stream")) {
      throw new Error("无效的备份响应 / Invalid backup response")
    }
    // Never truncate a previous backup, including when the server clock repeats a second.
    try {
      await directory.getFileHandle(name)
      throw new Error("同名备份已存在 / Backup already exists")
    } catch (error) {
      if (!(error instanceof DOMException && error.name === "NotFoundError")) throw error
    }
    signal.throwIfAborted()
    const file = await directory.getFileHandle(name, { create: true })
    created = true
    const writable = await file.createWritable()
    let received = 0
    let lastUpdate = 0
    await body.pipeThrough(new TransformStream<Uint8Array, Uint8Array>({
      transform(chunk, controller) {
        received += chunk.byteLength
        controller.enqueue(chunk)
        if (performance.now() - lastUpdate >= 150) {
          progress(received)
          lastUpdate = performance.now()
        }
      },
    })).pipeTo(writable, { signal })
    progress(received)
    return name
  } catch (error) {
    if (body && !body.locked) await body.cancel().catch(() => {})
    if (created && name) await directory.removeEntry(name).catch(() => {})
    throw error
  }
}
