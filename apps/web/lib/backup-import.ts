export type RestoreState = {
  phase: "uploading" | "checking" | "restoring" | "complete" | "invalid" | "failed"
  received: number
  message: string
}
export type ImportTicket = { id: string; chunk_size: number }

export function validArchive(file: Pick<File, "name" | "size"> | null) {
  return !!file && file.name.toLowerCase().endsWith(".tar.gz.enc") && file.size >= 32 &&
    file.size <= 8 * 1024 ** 3
}

export function canRestore(file: Pick<File, "name" | "size"> | null, password: string, confirmed: boolean) {
  return validArchive(file) && password.trim().length > 0 && confirmed
}

export async function uploadChunks(file: Blob, chunkSize: number,
  send: (offset: number, chunk: Blob) => Promise<RestoreState>, progress: (bytes: number) => void) {
  if (!Number.isInteger(chunkSize) || chunkSize < 5 * 1024 ** 2 || chunkSize > 8 * 1024 ** 2)
    throw new Error("Invalid upload chunk size")
  for (let offset = 0; offset < file.size;) {
    const chunk = file.slice(offset, offset + chunkSize)
    const { received, phase } = await send(offset, chunk)
    if (phase !== "uploading" || received !== offset + chunk.size) throw new Error("Invalid upload acknowledgement")
    offset = received
    progress(received)
  }
}

export function restoreFinished(state: RestoreState) {
  return ["complete", "invalid", "failed"].includes(state.phase)
}
