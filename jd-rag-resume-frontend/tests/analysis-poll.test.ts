import assert from "node:assert/strict";
import test from "node:test";

import {
  analysisPollTimeoutMs,
  mergeLatestAnalysisSummaries,
  pollAnalysisUntilSettled,
} from "../app/analysis-poll.ts";
import { ApiError, AUTH_SESSION_CHANGED_CODE, type Analysis } from "../app/lib/api.ts";

function analysis(status: Analysis["status"], id = 1): Analysis {
  return {
    id,
    resumeId: 1,
    resumeTitle: "resume",
    jobDescriptionId: 2,
    jobTitle: "job",
    matchScore: status === "COMPLETED" ? 80 : null,
    status,
    createdAt: "2026-08-20T00:00:00",
  };
}

test("poll timeout follows pendingTimeoutMinutes and is at least one minute", () => {
  assert.equal(analysisPollTimeoutMs(10), 600_000);
  assert.equal(analysisPollTimeoutMs(undefined), 600_000);
  assert.equal(analysisPollTimeoutMs(0), 600_000);
});

test("pollAnalysisUntilSettled keeps waiting past 60 seconds until completed", async () => {
  let clock = 0;
  let calls = 0;
  const result = await pollAnalysisUntilSettled(analysis("PENDING"), {
    timeoutMs: 600_000,
    now: () => clock,
    sleep: async () => {
      clock += 30_000;
    },
    fetchById: async () => {
      calls += 1;
      return analysis(calls >= 3 ? "COMPLETED" : "PENDING");
    },
  });
  assert.equal(result.timedOut, false);
  assert.equal(result.analysis.status, "COMPLETED");
  assert.ok(clock >= 60_000);
  assert.equal(calls, 3);
});

test("pollAnalysisUntilSettled reports timeout without throwing", async () => {
  let clock = 0;
  const result = await pollAnalysisUntilSettled(analysis("PENDING"), {
    timeoutMs: 3_000,
    now: () => clock,
    sleep: async (ms) => {
      clock += ms;
    },
    fetchById: async () => analysis("PENDING"),
  });
  assert.equal(result.timedOut, true);
  assert.equal(result.analysis.status, "PENDING");
  assert.equal(result.cancelled, false);
});

test("pollAnalysisUntilSettled cancels before a stale request fetches again", async () => {
  let active = true;
  let fetches = 0;
  const result = await pollAnalysisUntilSettled(analysis("PENDING"), {
    timeoutMs: 60_000,
    sleep: async () => {
      active = false;
    },
    shouldContinue: () => active,
    fetchById: async () => {
      fetches += 1;
      return analysis("PENDING");
    },
  });

  assert.equal(result.cancelled, true);
  assert.equal(fetches, 0);
});

test("analysis summary merging never regresses a settled row back to pending", () => {
  const pending = analysis("PENDING", 21);
  const completed = { ...pending, status: "COMPLETED" as const, matchScore: 91 };

  assert.deepEqual(mergeLatestAnalysisSummaries([completed], [pending]), [completed]);
  assert.deepEqual(mergeLatestAnalysisSummaries([pending], [completed]), [completed]);
});

test("pollAnalysisUntilSettled recovers from transient single-poll failures", async () => {
  let calls = 0;
  const result = await pollAnalysisUntilSettled(analysis("PENDING"), {
    timeoutMs: 60_000,
    sleep: async () => {},
    fetchById: async () => {
      calls += 1;
      if (calls === 1) throw new Error("network blip");
      if (calls === 2) throw new ApiError("HTTP_503", "service unavailable", 503);
      return analysis("COMPLETED");
    },
  });

  assert.equal(calls, 3);
  assert.equal(result.cancelled, false);
  assert.equal(result.timedOut, false);
  assert.equal(result.analysis.status, "COMPLETED");
});

test("pollAnalysisUntilSettled fails after bounded consecutive transient errors", async () => {
  let calls = 0;
  await assert.rejects(
    () => pollAnalysisUntilSettled(analysis("PENDING"), {
      timeoutMs: 60_000,
      sleep: async () => {},
      fetchById: async () => {
        calls += 1;
        throw new Error(`poll error ${calls}`);
      },
    }),
    /poll error 3/,
  );
  assert.equal(calls, 3);
});

test("pollAnalysisUntilSettled does not retry terminal 4xx or session-changed errors", async () => {
  let notFoundCalls = 0;
  await assert.rejects(
    () => pollAnalysisUntilSettled(analysis("PENDING"), {
      timeoutMs: 60_000,
      sleep: async () => {},
      fetchById: async () => {
        notFoundCalls += 1;
        throw new ApiError("NOT_FOUND", "missing", 404);
      },
    }),
    /missing/,
  );
  assert.equal(notFoundCalls, 1);

  let sessionChangedCalls = 0;
  await assert.rejects(
    () => pollAnalysisUntilSettled(analysis("PENDING"), {
      timeoutMs: 60_000,
      sleep: async () => {},
      fetchById: async () => {
        sessionChangedCalls += 1;
        throw new ApiError(AUTH_SESSION_CHANGED_CODE, "session changed", 401);
      },
    }),
    /session changed/,
  );
  assert.equal(sessionChangedCalls, 1);
});

test("pollAnalysisUntilSettled aborts sleep immediately when AbortSignal fires", async () => {
  const controller = new AbortController();
  let fetches = 0;
  const pending = pollAnalysisUntilSettled(analysis("PENDING"), {
    timeoutMs: 60_000,
    signal: controller.signal,
    fetchById: async () => {
      fetches += 1;
      return analysis("PENDING");
    },
  });
  controller.abort();
  const result = await pending;
  assert.equal(result.cancelled, true);
  assert.equal(fetches, 0);
});
