"use client";

import { useParams, useRouter } from "next/navigation";
import { FormEvent, useCallback, useEffect, useRef, useState } from "react";
import { apiRequest, visibleApiErrorMessage } from "../lib/api";
import { loadState } from "../view-states";

type UseEntityDetailOptions<T, F> = {
  endpoint: string;
  invalidIdMessage: string;
  loadErrorMessage: string;
  savedNotice: string;
  confirmDeleteMessage: (id: number) => string;
  listHref: string;
  emptyForm: F;
  toForm: (entity: T) => F;
};

export function useEntityDetail<T, F>({
  endpoint,
  invalidIdMessage,
  loadErrorMessage,
  savedNotice,
  confirmDeleteMessage,
  listHref,
  emptyForm,
  toForm,
}: UseEntityDetailOptions<T, F>) {
  const params = useParams<{ id: string }>();
  const router = useRouter();
  const rawId = params.id;
  const id = Number(rawId);
  const validId = Number.isFinite(id) && id > 0;

  const [entity, setEntity] = useState<T | null>(null);
  const [editing, setEditing] = useState(false);
  const [busy, setBusy] = useState("");
  const [error, setError] = useState("");
  const [loadError, setLoadError] = useState("");
  const [notice, setNotice] = useState("");
  const [form, setForm] = useState<F>(emptyForm);

  const toFormRef = useRef(toForm);
  const confirmDeleteRef = useRef(confirmDeleteMessage);
  const requestSeqRef = useRef(0);
  const mountedRef = useRef(true);

  useEffect(() => {
    toFormRef.current = toForm;
    confirmDeleteRef.current = confirmDeleteMessage;
  });

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
      requestSeqRef.current += 1;
    };
  }, []);

  const load = useCallback(async () => {
    if (!Number.isFinite(id) || id <= 0) {
      setLoadError(invalidIdMessage);
      return;
    }
    const seq = ++requestSeqRef.current;
    setBusy("load");
    setError("");
    setLoadError("");
    try {
      const data = await apiRequest<T>(`${endpoint}/${id}`);
      if (!mountedRef.current || seq !== requestSeqRef.current) return;
      setEntity(data);
      setForm(toFormRef.current(data));
    } catch (reason) {
      if (!mountedRef.current || seq !== requestSeqRef.current) return;
      const message = visibleApiErrorMessage(reason, loadErrorMessage);
      if (message == null) return;
      setLoadError(message);
    } finally {
      if (mountedRef.current && seq === requestSeqRef.current) setBusy("");
    }
  }, [endpoint, id, invalidIdMessage, loadErrorMessage]);

  useEffect(() => {
    const timer = window.setTimeout(() => void load(), 0);
    return () => window.clearTimeout(timer);
  }, [load]);

  async function save(event: FormEvent) {
    event.preventDefault();
    setBusy("save");
    setError("");
    try {
      const updated = await apiRequest<T>(`${endpoint}/${id}`, {
        method: "PUT",
        body: JSON.stringify(form),
      });
      if (!mountedRef.current) return;
      setEntity(updated);
      setEditing(false);
      setNotice(savedNotice);
    } catch (reason) {
      if (!mountedRef.current) return;
      const message = visibleApiErrorMessage(reason, "更新失败");
      if (message == null) return;
      setError(message);
    } finally {
      if (mountedRef.current) setBusy("");
    }
  }

  async function remove() {
    if (!window.confirm(confirmDeleteRef.current(id))) return;
    setBusy("delete");
    setError("");
    try {
      await apiRequest<void>(`${endpoint}/${id}`, { method: "DELETE" });
      router.replace(listHref);
    } catch (reason) {
      const message = visibleApiErrorMessage(reason, "删除失败");
      if (message == null) return;
      setError(message);
    } finally {
      setBusy("");
    }
  }

  function cancelEdit() {
    setEditing(false);
    if (entity) setForm(toFormRef.current(entity));
  }

  function clearMessages() {
    setError("");
    setLoadError("");
    setNotice("");
  }

  // A failed refresh keeps the loaded item on screen and reports in the toast; with nothing loaded the page shows retry.
  const view = loadState({ hasData: !!entity, loading: busy === "load" || !loadError, error: loadError });
  const toastError = error || (entity ? loadError : "");

  return {
    id,
    rawId,
    validId,
    entity,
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
  };
}
