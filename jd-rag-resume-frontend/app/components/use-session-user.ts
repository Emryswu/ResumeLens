"use client";

import { useRouter } from "next/navigation";
import { useCallback, useEffect, useRef, useState } from "react";
import { AUTH_EXPIRED_EVENT, logoutSession, refreshSession, type User } from "../lib/api";
import { HOME_PATH } from "../workspace-nav";

export type SessionStatus = "checking" | "signedIn" | "signedOut";

/**
 * Session guard: restores the session on mount. Pages other than the home page send a visitor without one back
 * to the home page, which signs them in; the home page passes {@code signInHere} and shows its own sign-in form.
 */
export function useSessionUser({
  signInHere = false,
  onAuthExpired,
}: { signInHere?: boolean; onAuthExpired?: () => void } = {}) {
  const router = useRouter();
  const [user, setUser] = useState<User | null>(null);
  const [status, setStatus] = useState<SessionStatus>("checking");
  const routerRef = useRef(router);
  const onAuthExpiredRef = useRef(onAuthExpired);
  const authActionRef = useRef(0);

  useEffect(() => {
    routerRef.current = router;
    onAuthExpiredRef.current = onAuthExpired;
  });

  const signedOut = useCallback(() => {
    authActionRef.current += 1;
    setUser(null);
    setStatus("signedOut");
    if (!signInHere) routerRef.current.replace(HOME_PATH);
  }, [signInHere]);

  const handleAuthExpired = useCallback(() => {
    signedOut();
    onAuthExpiredRef.current?.();
  }, [signedOut]);

  useEffect(() => {
    let active = true;
    const actionSeq = authActionRef.current;
    window.addEventListener(AUTH_EXPIRED_EVENT, handleAuthExpired);
    void refreshSession().then((session) => {
      if (!active || actionSeq !== authActionRef.current) return;
      if (!session) {
        signedOut();
        return;
      }
      setUser(session.user);
      setStatus("signedIn");
    });
    return () => {
      active = false;
      window.removeEventListener(AUTH_EXPIRED_EVENT, handleAuthExpired);
    };
  }, [handleAuthExpired, signedOut]);

  const logout = useCallback(() => {
    void logoutSession();
    signedOut();
  }, [signedOut]);

  /** After the page's own sign-in form succeeded. */
  const signedIn = useCallback((next: User) => {
    authActionRef.current += 1;
    setUser(next);
    setStatus("signedIn");
  }, []);

  return { user, status, logout, signedIn };
}
