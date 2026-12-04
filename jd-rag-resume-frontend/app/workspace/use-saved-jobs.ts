import { useCallback, useEffect, useRef, useState } from "react";
import type { Dispatch, SetStateAction } from "react";
import type { User } from "../lib/api";
import { bookmarkKey, parseBookmarks } from "../workspace-bookmarks";

// A loaded list remembers whose bookmarks it holds. Right after an account switch the previous account's list is
// still in state until storage is read again; tagging it with its owner keeps it from being shown or saved as the new
// account's.
type OwnedBookmarks = { owner: number; ids: number[] } | null;

const NO_BOOKMARKS: number[] = [];

function idsFor(state: OwnedBookmarks, userId: number | undefined): number[] | null {
  return state && userId !== undefined && state.owner === userId ? state.ids : null;
}

export function useSavedJobs(user: User | null, setError: Dispatch<SetStateAction<string>>) {
  const [loaded, setLoadedState] = useState<OwnedBookmarks>(null);
  const loadedRef = useRef(loaded);
  const setLoaded = useCallback((next: OwnedBookmarks) => {
    loadedRef.current = next;
    setLoadedState(next);
  }, []);

  useEffect(() => {
    const timer = window.setTimeout(() => {
      if (!user) { setLoaded(null); return; }
      try { setLoaded({ owner: user.id, ids: parseBookmarks(localStorage.getItem(bookmarkKey(user.id))) }); }
      catch { setLoaded({ owner: user.id, ids: [] }); }
    }, 0);
    return () => window.clearTimeout(timer);
  }, [setLoaded, user]);

  const clearSavedJobs = useCallback(() => setLoaded(null), [setLoaded]);

  // Side effects stay outside the state updater: React may run an updater twice (StrictMode does).
  const toggleBookmark = useCallback((id: number) => {
    if (!user) return;
    const key = bookmarkKey(user.id);
    let next: number[];
    try {
      // This account's list may not be loaded yet: read it from storage rather than reuse another account's.
      const current = idsFor(loadedRef.current, user.id) ?? parseBookmarks(localStorage.getItem(key));
      next = current.includes(id) ? current.filter((item) => item !== id) : [...current, id];
      localStorage.setItem(key, JSON.stringify(next));
    } catch {
      setError("浏览器无法保存收藏，请检查存储权限后重试");
      return;
    }
    setLoaded({ owner: user.id, ids: next });
  }, [setError, setLoaded, user]);

  const savedJobs = idsFor(loaded, user?.id) ?? NO_BOOKMARKS;
  return { savedJobs, clearSavedJobs, toggleBookmark };
}
