import assert from "node:assert/strict";
import { mkdir, mkdtemp, readFile, rm, rmdir } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { fileStore } from "../src/file-store.mjs";

test("write failure rejects the failing call, rolls back in-memory state, and leaves subsequent operations healthy", async (t) => {
  const dir = await mkdtemp(join(tmpdir(), "resumelens-filestore-test-"));
  t.after(async () => { await rm(dir, { recursive: true, force: true }); });

  const filePath = join(dir, "state.json");
  const store = await fileStore(filePath);
  await store.set("existing", { count: 1 });

  // Block atomic write by placing a directory at the .tmp path.
  await mkdir(filePath + ".tmp");

  await assert.rejects(() => store.set("existing", { count: 99 }));
  await assert.rejects(() => store.set("newKey", { count: 2 }));
  await assert.rejects(() => store.remove("existing"));

  // Subsequent reads work and reflect the last persisted disk state.
  assert.deepEqual(await store.get("existing"), { count: 1 });
  assert.equal(await store.get("newKey"), undefined);
  assert.deepEqual(await store.keys(), ["existing"]);
  assert.deepEqual(JSON.parse(await readFile(filePath, "utf8")), { existing: { count: 1 } });

  // Once the disk condition clears, subsequent writes succeed without carrying stale failed mutations.
  await rmdir(filePath + ".tmp");
  await store.set("after", { count: 3 });

  assert.deepEqual(await store.get("existing"), { count: 1 });
  assert.equal(await store.get("newKey"), undefined);
  assert.deepEqual(await store.get("after"), { count: 3 });
  assert.deepEqual(JSON.parse(await readFile(filePath, "utf8")), {
    existing: { count: 1 },
    after: { count: 3 },
  });
});
