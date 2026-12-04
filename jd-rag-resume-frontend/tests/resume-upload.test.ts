import assert from "node:assert/strict";
import test from "node:test";

import { readdir, readFile } from "node:fs/promises";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { appendResumeUploadFields, prepareResumeUploadDraft, resumeFormFrom } from "../app/resume-upload.ts";

test("selecting a PDF clears sample rawText so the backend extracts the uploaded file", () => {
  const draft = prepareResumeUploadDraft({
    title: "Java 后端开发简历",
    candidateName: "张三",
    phone: "13800000000",
    email: "zhangsan@example.com",
    rawText: "示例简历文本",
  }, "arthur-resume.pdf");

  assert.equal(draft.rawText, "");

  const form = new FormData();
  appendResumeUploadFields(form, draft);
  assert.equal(form.has("rawText"), false);
});

test("selecting a file derives a title only when the title is empty", () => {
  const draft = prepareResumeUploadDraft({
    title: "",
    candidateName: "Arthur",
    phone: "",
    email: "",
    rawText: "stale text",
  }, "arthur-resume.pdf");

  assert.equal(draft.title, "arthur-resume");
  assert.equal(draft.candidateName, "Arthur");
});

test("file upload serialization ignores stale rawText even if async state races", () => {
  const form = new FormData();
  appendResumeUploadFields(form, {
    title: "Arthur Resume",
    candidateName: "Arthur",
    phone: "",
    email: "arthur@example.com",
    rawText: "stale text from a previously selected txt file",
  });

  assert.equal(form.get("title"), "Arthur Resume");
  assert.equal(form.get("candidateName"), "Arthur");
  assert.equal(form.get("email"), "arthur@example.com");
  assert.equal(form.has("rawText"), false);
});

test("the rawText field is not rendered while a file is attached", async () => {
  const sectionSrc = await readFile(new URL("../app/components/workspace/ResumeLibrarySection.tsx", import.meta.url), "utf8");
  // A file upload takes its text from the server's parser only; the paste box is not even on screen meanwhile.
  assert.match(sectionSrc, /\{!file && <label>简历正文<textarea/);
});

test("no frontend code reads an uploaded file's text in the browser", async () => {
  // Scan the whole app, not one file: the file picker has already moved once (into use-library-editors.ts).
  const appDir = fileURLToPath(new URL("../app/", import.meta.url));
  const sources = (await readdir(appDir, { recursive: true })).filter((name) => /\.tsx?$/.test(name));
  assert.ok(sources.includes(join("workspace", "use-library-editors.ts")), "the file picker's module is scanned");
  for (const name of sources) {
    assert.doesNotMatch(await readFile(join(appDir, name), "utf8"), /\b(?:next)?[Ff]ile\.text\(\)/, name);
  }
});

test("list-to-editor form does not invent resume text when rawText is omitted", () => {
  const form = resumeFormFrom({
    title: "Backend resume",
    candidateName: "Arthur",
    phone: "123",
    email: "a@example.com",
  });
  assert.equal(form.rawText, "");
  assert.equal(form.title, "Backend resume");
});

test("workbench reloads resume detail before editing so list DTO can omit rawText", async () => {
  const editorsSrc = await readFile(new URL("../app/workspace/use-library-editors.ts", import.meta.url), "utf8");
  assert.match(editorsSrc, /apiRequest<Resume>\(`\/api\/resumes\/\$\{item\.id\}`\)/);
  assert.match(editorsSrc, /resumeFormFrom\(detail\)/);
});
