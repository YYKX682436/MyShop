import test from "node:test"
import assert from "node:assert/strict"
import { canRestore, restoreFinished, uploadChunks } from "./backup-import.ts"

test("restore requires a supported archive, its password and explicit confirmation", () => {
  const file = { name: "shop.tar.gz.enc", size: 1234 }
  assert.ok(canRestore(file, "example password", true))
  for (const args of [[null,"p",true], [file," ",true], [file,"p",false],
    [{...file, size: 9 * 1024 ** 3},"p",true], [{...file, name:"shop.gz"},"p",true]])
    assert.equal(canRestore(...args), false)
})

test("upload slices sequentially, advancing only after the server acknowledges the offset", async () => {
  const size = 6 << 20, file = new Blob([new Uint8Array(size * 2 + 3)])
  const chunks = [], progress = []
  await uploadChunks(file, size, async (offset, chunk) => {
    chunks.push([offset, chunk.size])
    return { phase: "uploading", received: offset + chunk.size }
  }, n => progress.push(n))
  assert.deepEqual(chunks, [[0,size],[size,size],[size*2,3]])
  assert.deepEqual(progress, [size,size*2,file.size])
  await assert.rejects(uploadChunks(file, size, async () => ({phase:"uploading",received:0}), assert.fail))
})
test("polls preflight and maintenance until a terminal receipt", () => {
  for (const phase of ["uploading","checking","restoring"]) assert.equal(restoreFinished({phase}),false)
  for (const phase of ["complete","invalid","failed"]) assert.equal(restoreFinished({phase}),true)
})
