import test from "node:test"
import assert from "node:assert/strict"
import { saveFile, attachmentFilename } from "./native-files.ts"

test("native receives exact UTF-8 bytes; accepted failure never starts a browser download", async () => {
  const blob = new Blob([new TextEncoder().encode("中文卡密\n卡号：甲\n密码：乙\n")], { type: "text/plain;charset=utf-8" })
  let received
  globalThis.window = { aikayunFiles: { version: 1, transfer: async (file, name, action) => { received = { file, name, action } } } }
  try {
    await saveFile(blob, "myshop-card-keys.txt")
    assert.equal(received.file, blob)
    assert.equal(await received.file.text(), "中文卡密\n卡号：甲\n密码：乙\n")
    assert.equal(received.name, "myshop-card-keys.txt")
    assert.equal(received.action, "save")
    window.aikayunFiles.transfer = async () => { throw new Error("用户取消") }
    await assert.rejects(saveFile(blob, "keys.txt"), /用户取消/)
  } finally { delete globalThis.window }
})

test("ordinary browser uses an attached download anchor and delayed URL release", async () => {
  const calls = []
  const original = { create: URL.createObjectURL, revoke: URL.revokeObjectURL }
  URL.createObjectURL = () => "blob:controlled"
  URL.revokeObjectURL = url => calls.push(["revoke", url])
  globalThis.document = { createElement: () => ({ click() { calls.push(["click", this.href, this.download]) }, remove() { calls.push(["remove"]) } }), body: { append() { calls.push(["append"]) } } }
  globalThis.window = { setTimeout(callback, delay) { calls.push(["delay", delay]); callback() } }
  try {
    await saveFile(new Blob(["safe"]), "中文.txt")
    assert.deepEqual(calls, [["append"], ["click", "blob:controlled", "中文.txt"], ["remove"], ["delay", 30000], ["revoke", "blob:controlled"]])
  } finally { URL.createObjectURL = original.create; URL.revokeObjectURL = original.revoke; delete globalThis.window; delete globalThis.document }
})

test("attachment filenames support UTF-8 and quoted names, sanitize paths and controls", () => {
  assert.equal(attachmentFilename("attachment; filename*=UTF-8''%E9%99%84%E4%BB%B6.svg", "fallback.svg"), "附件.svg")
  assert.equal(attachmentFilename('attachment; filename="../bad\\path.svg"', "fallback.svg"), "_bad_path.svg")
  assert.equal(attachmentFilename(null, "附件-123.png"), "附件-123.png")
  assert.equal(attachmentFilename("attachment; filename*=UTF-8''%zz", "fallback.svg"), "fallback.svg")
})
