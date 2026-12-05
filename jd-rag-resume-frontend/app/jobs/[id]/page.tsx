"use client";

import { CircleAlert, CircleCheck, FileText, RotateCw, X } from "lucide-react";
import Link from "next/link";
import { AppShell } from "../../components/AppShell";
import { JobApplicationPanel } from "../../components/JobApplicationPanel";
import { EmptyState, ErrorState, Skeleton } from "../../components/StateBlock";
import { useEntityDetail } from "../../components/use-entity-detail";
import { useSessionUser } from "../../components/use-session-user";
import type { Job } from "../../lib/api";
import { workspaceHref } from "../../workspace-nav";

const EMPTY_FORM = {
  title: "",
  companyName: "",
  location: "",
  employmentType: "全职",
  description: "",
  requirements: "",
};

function toJobForm(data: Job) {
  return {
    title: data.title || "",
    companyName: data.companyName || "",
    location: data.location || "",
    employmentType: data.employmentType || "全职",
    description: data.description || "",
    requirements: data.requirements || "",
  };
}

export default function JobDetailPage() {
  const { user, logout } = useSessionUser();
  const {
    rawId,
    validId,
    entity: job,
    editing,
    setEditing,
    busy,
    loadError,
    toastError,
    notice,
    form,
    setForm,
    view,
    load,
    save,
    remove,
    cancelEdit,
    clearMessages,
  } = useEntityDetail<Job, typeof EMPTY_FORM>({
    endpoint: "/api/job-descriptions",
    invalidIdMessage: "无效的职位 ID",
    loadErrorMessage: "加载职位失败",
    savedNotice: "职位已更新",
    confirmDeleteMessage: (id) => `确认删除职位 #${id}？`,
    listHref: workspaceHref("jobs"),
    emptyForm: EMPTY_FORM,
    toForm: toJobForm,
  });

  return (
    <AppShell
      title={job ? job.title : `职位 #${rawId}`}
      activeView="jobs"
      back={{ href: workspaceHref("jobs"), label: "职位库" }}
      user={user}
      onLogout={logout}
      actions={
        <>
          <button className="ghost" type="button" onClick={() => void load()} disabled={!!busy || !validId}>
            <RotateCw size={16} aria-hidden="true" />刷新
          </button>
          {job && !editing && (
            <button className="ghost accent" type="button" onClick={() => setEditing(true)} disabled={!!busy}>
              编辑
            </button>
          )}
          {job && (
            <button className="ghost danger" type="button" onClick={() => void remove()} disabled={!!busy}>
              删除
            </button>
          )}
        </>
      }
    >
      {(toastError || notice) && (
        <div className={`toast ${toastError ? "error" : "success"}`} role={toastError ? "alert" : "status"}>
          {toastError ? <CircleAlert size={20} aria-hidden="true" /> : <CircleCheck size={20} aria-hidden="true" />}
          {toastError || notice}
          <button type="button" aria-label="关闭通知" onClick={clearMessages}><X size={18} aria-hidden="true" /></button>
        </div>
      )}

      {view === "loading" && <Skeleton className="detail-skeleton" label="正在读取职位" lines={6} />}
      {view === "error" && (
        <div className="state-panel detail-state">
          <ErrorState title="职位没有加载出来" text={loadError} onRetry={validId ? () => void load() : undefined}
            action={<Link className="ghost" href={workspaceHref("jobs")}>返回职位库</Link>} />
        </div>
      )}

      {job && !editing && (
        <section className="detail-card">
          <div className="detail-meta">
            <div><span>ID</span><strong>#{job.id}</strong></div>
            <div><span>公司</span><strong title={job.companyName}>{job.companyName}</strong></div>
            <div><span>地点</span><strong title={job.location || "—"}>{job.location || "—"}</strong></div>
            <div><span>类型</span><strong title={job.employmentType || "—"}>{job.employmentType || "—"}</strong></div>
            <div><span>更新</span><strong>{job.updatedAt ? new Date(job.updatedAt).toLocaleString("zh-CN") : "—"}</strong></div>
          </div>
          <h2>岗位描述</h2>
          {job.description
            ? <pre className="detail-body">{job.description}</pre>
            : <EmptyState compact icon={FileText} title="还没有填写岗位描述" text="点「编辑」补充后，匹配时会用到这部分内容。"
              action={<button className="ghost" type="button" onClick={() => setEditing(true)} disabled={!!busy}>编辑</button>} />}
          <h2>任职要求</h2>
          {job.requirements
            ? <pre className="detail-body">{job.requirements}</pre>
            : <EmptyState compact icon={FileText} title="还没有填写任职要求" text="点「编辑」补充后，匹配时会用到这部分内容。"
              action={<button className="ghost" type="button" onClick={() => setEditing(true)} disabled={!!busy}>编辑</button>} />}
          <div className="form-actions">
            <Link className="secondary" href={workspaceHref("match", { jobId: job.id })}>
              用此职位去匹配
            </Link>
          </div>
        </section>
      )}

      {job && !editing && user && <JobApplicationPanel key={`${user.id}:${job.id}`} jobId={job.id} />}

      {job && editing && (
        <form className="detail-card" onSubmit={save}>
          <div className="field-row">
            <label>职位名称<input required value={form.title} onChange={(e) => setForm({ ...form, title: e.target.value })} /></label>
            <label>公司名称<input required value={form.companyName} onChange={(e) => setForm({ ...form, companyName: e.target.value })} /></label>
          </div>
          <div className="field-row">
            <label>工作地点<input value={form.location} onChange={(e) => setForm({ ...form, location: e.target.value })} /></label>
            <label>用工类型<input value={form.employmentType} onChange={(e) => setForm({ ...form, employmentType: e.target.value })} /></label>
          </div>
          <label>岗位描述<textarea required rows={6} value={form.description} onChange={(e) => setForm({ ...form, description: e.target.value })} /></label>
          <label>任职要求<textarea rows={6} value={form.requirements} onChange={(e) => setForm({ ...form, requirements: e.target.value })} /></label>
          <div className="form-actions">
            <button className="secondary" disabled={busy === "save"}>{busy === "save" ? "保存中…" : "保存修改"}</button>
            <button className="ghost" type="button" onClick={cancelEdit}>取消</button>
          </div>
        </form>
      )}
    </AppShell>
  );
}
