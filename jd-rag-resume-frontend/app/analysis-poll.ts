import { ApiError, isAuthSessionChangedError, type Analysis, type AnalysisSummary } from "./lib/api.ts";

export type AnalysisPollResult = {
  analysis: Analysis;
  timedOut: boolean;
  cancelled: boolean;
};

export function analysisPollTimeoutMs(pendingTimeoutMinutes?: number) {
  const minutes = Number.isFinite(pendingTimeoutMinutes) && (pendingTimeoutMinutes ?? 0) > 0
    ? Number(pendingTimeoutMinutes)
    : 10;
  return Math.max(60_000, minutes * 60_000);
}

export function mergeLatestAnalysisSummaries(
  remote: AnalysisSummary[],
  local: AnalysisSummary[],
) {
  const latest = new Map<string, AnalysisSummary>();
  for (const item of [...remote, ...local]) {
    const key = `${item.resumeId}:${item.jobDescriptionId}`;
    const previous = latest.get(key);
    if (!previous
        || item.id > previous.id
        || (item.id === previous.id && previous.status === "PENDING" && item.status !== "PENDING")) {
      latest.set(key, item);
    }
  }
  return [...latest.values()];
}

const DEFAULT_MAX_CONSECUTIVE_ERRORS = 3;

function isRetryablePollError(reason: unknown): boolean {
  if (isAuthSessionChangedError(reason)) return false;
  if (reason instanceof ApiError && reason.status >= 400 && reason.status < 500 && reason.status !== 408 && reason.status !== 429) {
    return false;
  }
  return true;
}

function defaultSleep(ms: number, signal?: AbortSignal): Promise<void> {
  if (signal?.aborted) return Promise.resolve();
  return new Promise((resolve) => {
    const timer = setTimeout(() => {
      signal?.removeEventListener("abort", onAbort);
      resolve();
    }, ms);
    function onAbort() {
      clearTimeout(timer);
      resolve();
    }
    signal?.addEventListener("abort", onAbort, { once: true });
  });
}

export async function pollAnalysisUntilSettled(
  initial: Analysis,
  options: {
    fetchById: (id: number, signal?: AbortSignal) => Promise<Analysis>;
    timeoutMs: number;
    now?: () => number;
    sleep?: (ms: number, signal?: AbortSignal) => Promise<void>;
    onProgress?: (current: Analysis) => void;
    shouldContinue?: () => boolean;
    signal?: AbortSignal;
    maxConsecutiveErrors?: number;
  },
): Promise<AnalysisPollResult> {
  let current = initial;
  const now = options.now ?? Date.now;
  const sleep = options.sleep ?? defaultSleep;
  const maxConsecutiveErrors = Math.max(1, options.maxConsecutiveErrors ?? DEFAULT_MAX_CONSECUTIVE_ERRORS);
  const isCancelled = () => Boolean(options.signal?.aborted) || (options.shouldContinue ? !options.shouldContinue() : false);

  if (isCancelled()) {
    return { analysis: current, timedOut: false, cancelled: true };
  }
  options.onProgress?.(current);
  const deadline = now() + options.timeoutMs;
  let consecutiveErrors = 0;

  while (current.status === "PENDING" && now() < deadline) {
    if (isCancelled()) {
      return { analysis: current, timedOut: false, cancelled: true };
    }
    await sleep(pollIntervalMs(deadline - now()), options.signal);
    if (isCancelled()) {
      return { analysis: current, timedOut: false, cancelled: true };
    }
    try {
      current = await options.fetchById(current.id, options.signal);
      consecutiveErrors = 0;
      if (isCancelled()) {
        return { analysis: current, timedOut: false, cancelled: true };
      }
      options.onProgress?.(current);
    } catch (reason) {
      if (isCancelled()) {
        return { analysis: current, timedOut: false, cancelled: true };
      }
      consecutiveErrors += 1;
      if (!isRetryablePollError(reason) || consecutiveErrors >= maxConsecutiveErrors) {
        throw reason;
      }
    }
  }

  return {
    analysis: current,
    timedOut: current.status === "PENDING",
    cancelled: false,
  };
}

function pollIntervalMs(remainingMs: number) {
  if (remainingMs > 5 * 60_000) return 2_000;
  if (remainingMs > 60_000) return 1_500;
  return 1_000;
}
