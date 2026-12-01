import test from "node:test"
import assert from "node:assert/strict"
import { canExport, writeBackup } from "./local-backup.ts"

const name = "myshop-backup-20261202-120000.tar.gz.enc"
function download(stream) {
  return new Response(stream, { headers: { "Content-Disposition": `attachment; filename="${name}"`, "Content-Type": "application/octet-stream" } })
}
function directory(writable) {
  const operations = []
  return {
    operations,
    async getFileHandle(file, options) {
      assert.equal(file, name)
      if (!options?.create) throw new DOMException("missing", "NotFoundError")
      operations.push("create")
      return { createWritable: async () => writable }
    },
    async removeEntry(file) { operations.push("remove " + file) },
  }
}

test("export requires switch, password, selected or confirmed destination and idle state", () => {
  for (const enabled of [true, false]) for (const configured of [true, false])
    for (const selected of [true, false]) for (const busy of [true, false])
      assert.equal(canExport({ enabled, backup_password_configured: configured }, selected, busy), enabled && configured && selected && !busy)
  assert.equal(canExport(null, true, false), false)
})

test("writes before EOF, counts all bytes and commits only on successful EOF", async () => {
  let source, firstWrite
  const written = new Promise(resolve => { firstWrite = resolve })
  const response = download(new ReadableStream({ start(controller) { source = controller } }))
  const chunks = [], progress = []
  let closed = false
  const folder = directory(new WritableStream({
    write(chunk) { chunks.push(...chunk); firstWrite() },
    close() { closed = true },
  }))
  const pending = writeBackup(response, folder, new AbortController().signal, count => progress.push(count))
  source.enqueue(Uint8Array.of(1, 2))
  await written
  assert.equal(closed, false)
  source.enqueue(Uint8Array.of(3)); source.close()
  assert.equal(await pending, name)
  assert.deepEqual(chunks, [1, 2, 3])
  assert.equal(progress.at(-1), 3)
  assert.equal(closed, true)
})

test("network failure aborts the staged write and removes its new file", async () => {
  let aborted = false
  const folder = directory(new WritableStream({ abort() { aborted = true } }))
  const broken = download(new ReadableStream({ start(controller) { controller.error(new Error("disconnect")) } }))
  await assert.rejects(writeBackup(broken, folder, new AbortController().signal, () => {}), /disconnect/)
  assert.equal(aborted, true)
  assert.deepEqual(folder.operations, ["create", "remove " + name])
})

test("rejects denied/invalid responses and existing backups without creating or deleting files", async () => {
  const folder = directory()
  const signal = new AbortController().signal
  await assert.rejects(writeBackup(new Response('{"message":"disabled"}', { status: 403 }), folder, signal, () => {}), /disabled/)
  await assert.rejects(writeBackup(new Response("login"), folder, signal, () => {}), /Invalid/)
  let calls = 0
  folder.getFileHandle = async () => { calls++; return {} }
  await assert.rejects(writeBackup(download("data"), folder, signal, () => {}), /already exists/)
  assert.equal(calls, 1)
  assert.deepEqual(folder.operations, [])
})
