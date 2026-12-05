import { useCallback, useRef, useState } from "react";

export type SelectedId = number | "";
export type Selection = { resumeId: SelectedId; jobId: SelectedId };

// The selected resume and job, plus a ref that always holds the latest choice. Async work started earlier (the
// first workspace load is kicked off from a mount effect) must decide "is anything selected yet?" from the ref:
// reading the state it closed over would see the first render's empty selection and replace a choice that arrived
// meanwhile, such as the ?jobId= a job page links to.
export function useWorkspaceSelection() {
  const [selectedResumeId, setSelectedResumeId] = useState<SelectedId>("");
  const [selectedJobId, setSelectedJobId] = useState<SelectedId>("");
  const latest = useRef<Selection>({ resumeId: "", jobId: "" });

  const selectResume = useCallback((next: SelectedId) => {
    latest.current = { ...latest.current, resumeId: next };
    setSelectedResumeId(next);
  }, []);

  const selectJob = useCallback((next: SelectedId) => {
    latest.current = { ...latest.current, jobId: next };
    setSelectedJobId(next);
  }, []);

  const currentSelection = useCallback((): Selection => latest.current, []);

  return { selectedResumeId, selectedJobId, selectResume, selectJob, currentSelection };
}

// What to fill in after a load: only the slots still empty at that moment, and only with an item that exists.
export function emptySlotDefaults(
  current: Selection,
  firstResumeId: number | undefined,
  firstJobId: number | undefined,
): Partial<Record<"resumeId" | "jobId", number>> {
  const defaults: Partial<Record<"resumeId" | "jobId", number>> = {};
  if (current.resumeId === "" && firstResumeId !== undefined) defaults.resumeId = firstResumeId;
  if (current.jobId === "" && firstJobId !== undefined) defaults.jobId = firstJobId;
  return defaults;
}
