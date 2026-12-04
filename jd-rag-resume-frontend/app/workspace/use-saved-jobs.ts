import { useCallback, useEffect, useRef, useState } from "react";
import type { Dispatch, SetStateAction } from "react";
import type { User } from "../lib/api";
import { bookmarkKey, parseBookmarks } from "../workspace-bookmarks";

export function useSavedJobs(user: User | null, setError: Dispatch<SetStateAction<string>>) {
  const [savedJobs, setSavedJobsState] = useState<number[]>([]);
  const savedJobsRef = useRef(savedJobs);
  const setSavedJobs = useCallback((next: number[]) => {
    savedJobsRef.current = next;
    setSavedJobsState(next);
  }, []);

  useEffect(() => {
    const timer = window.setTimeout(() => {
      try { setSavedJobs(user ? parseBookmarks(localStorage.getItem(bookmarkKey(user.id))) : []); }
      catch { setSavedJobs([]); }
    }, 0);
    return () => window.clearTimeout(timer);
  }, [setSavedJobs, user]);

  // Side effects stay outside the state updater: React may run an updater twice (StrictMode does).
  const toggleBookmark = useCallback((id: number) => {
    if (!user) return;
    const current = savedJobsRef.current;
    const next = current.includes(id) ? current.filter((item) => item !== id) : [...current, id];
    try {
      localStorage.setItem(bookmarkKey(user.id), JSON.stringify(next));
    } catch {
      setError("浏览器无法保存收藏，请检查存储权限后重试");
      return;
    }
    setSavedJobs(next);
  }, [setError, setSavedJobs, user]);

  return { savedJobs, setSavedJobs, toggleBookmark };
}
