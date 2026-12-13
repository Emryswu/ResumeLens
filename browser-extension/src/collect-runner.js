(function exposeCollectRunner(root, factory) {
  const node = typeof module === "object" && module.exports;
  const runner = factory(
    node ? require("./boss-search.js") : root.ResumeLensBossSearch,
    node ? require("./boss-list-extractor.js") : root.ResumeLensBossListExtractor,
    node ? require("./collect-status.js") : root.ResumeLensCollectStatus,
  );
  if (node) module.exports = runner;
  root.ResumeLensCollectRunner = runner;
})(typeof globalThis !== "undefined" ? globalThis : this, function createCollectRunnerModule(search, list, messages) {
  "use strict";

  const KEY_PREFIX = "collect-task:";
  /** Pages read per Shanghai day, in persistent storage so a browser restart does not reset it. */
  const DAILY_PREFIX = "collect-daily-pages:";
  const BUDGET_DATE_FORMAT = new Intl.DateTimeFormat("en-CA", {
    timeZone: "Asia/Shanghai", year: "numeric", month: "2-digit", day: "2-digit",
  });
  const LOAD_TIMEOUT_MS = 30_000;
  const FIRST_READ_WAIT_MS = 15_000;
  const SCROLL_WAIT_MS = 10_000;
  /** Finished tasks stay readable this long so a reconnecting page can still collect the result. */
  const RETENTION_MS = 2 * 60 * 60 * 1000;
  /** When the last detail page was opened, so back-to-back verifications are spaced like page turns. */
  const DETAIL_LAST_OPENED_KEY = "collect-detail-last-opened";
  const MAX_PENDING_CANCELS = 64;

  const { STOP_MESSAGES } = messages;

  /** A failure the browser adapter reports with one of the stop codes above. */
  class CollectStop extends Error {
    constructor(code) {
      super(Object.hasOwn(STOP_MESSAGES, code) ? STOP_MESSAGES[code] : code);
      this.code = code;
    }
  }

  /**
   * Runs BOSS collection tasks. Every state change is written to {@code storage} before it is
   * announced, so a service worker that is restarted mid-task can still tell the page what
   * happened: the task keeps the epoch of the worker that ran it, and a later worker with a
   * different epoch reports it as stopped with WORKER_RESTARTED instead of leaving it hanging.
   *
   * Every BOSS page the task loads (the first page, and each scroll that loads another) first
   * takes one unit of the daily page budget; a task that finds the budget spent ends there with
   * what it has read.
   *
   * Each detail verification is a task of its own, so the page-turn pause inside a search does
   * not cover it: a verification that follows another waits a random page delay first, and closes
   * the previous verification's tab before opening its own.
   *
   * Dependencies: browser { hasBossPermission, armApiCapture, disarmApiCapture, openTab,
   * showProgress, waitForLoad, readPage, readDetail }, storage { get, set, remove, keys } (per session), daily { get, set,
   * remove, keys } (persistent), random() in [0, 1),
   * sleep(ms), now(), epoch.
   */
  function create(deps) {
    const { browser, storage, daily, random, sleep, now, epoch, verifyTicket } = deps;
    function today() {
      return BUDGET_DATE_FORMAT.format(now());
    }
    const listeners = new Map();
    const cancelled = new Set();
    const starting = new Map();
    const running = new Map();
    // Starts are serialized so two pages cannot both pass the "nothing else is running" check.
    let startQueue = Promise.resolve();

    function rememberCancelled(taskId) {
      if (cancelled.has(taskId)) cancelled.delete(taskId);
      cancelled.add(taskId);
      if (cancelled.size <= MAX_PENDING_CANCELS) return;
      for (const candidate of cancelled) {
        if (cancelled.size <= MAX_PENDING_CANCELS) break;
        if (!running.has(candidate) && !starting.has(candidate)) {
          cancelled.delete(candidate);
        }
      }
    }

    function start(rawCommand) {
      const taskId = typeof rawCommand?.taskId === "string" ? rawCommand.taskId : "";
      if (taskId) starting.set(taskId, (starting.get(taskId) || 0) + 1);
      const result = startQueue.then(async () => {
        try {
          return await startNow(rawCommand);
        } finally {
          if (taskId) {
            const count = (starting.get(taskId) || 1) - 1;
            if (count <= 0) {
              starting.delete(taskId);
              if (!running.has(taskId)) cancelled.delete(taskId);
            } else {
              starting.set(taskId, count);
            }
          }
        }
      });
      startQueue = result.catch(() => undefined);
      return result;
    }

    async function startNow(rawCommand) {
      const validation = rawCommand?.mode === "detail"
        ? search.validateDetailCommand(rawCommand)
        : search.validateCommand(rawCommand);
      if (!validation.ok) return { ok: false, code: "INVALID_COMMAND", error: validation.error };
      const command = validation.command;
      const ticket = typeof rawCommand?.collectTicket === "string" ? rawCommand.collectTicket.trim() : "";
      if (verifyTicket && !ticket) {
        return { ok: false, code: "TICKET_REQUIRED", error: STOP_MESSAGES.TICKET_REQUIRED };
      }
      const existing = await status(command.taskId);
      // Starting is idempotent: a page that reconnects with the same id gets the same task back.
      if (existing) return { ok: true, task: existing };
      if (command.budgetDate !== today()) {
        return { ok: false, code: "DAILY_LIMIT", error: "本次页数额度已跨日，请重新发起采集" };
      }
      for (const other of await allTasks()) {
        if (other.status === "running" && other.epoch === epoch) {
          return { ok: false, code: "BUSY", error: "插件正在执行另一次采集，请等它结束" };
        }
      }
      if ((await dailyPagesUsed()) >= search.LIMITS.maxPagesPerDay) {
        return { ok: false, code: "DAILY_LIMIT", error: STOP_MESSAGES.DAILY_LIMIT };
      }
      if (verifyTicket) {
        const action = command.mode === "detail" ? "verifyBossJob" : "collectBossJobs";
        let valid = false;
        try {
          valid = Boolean(await verifyTicket({
            taskId: command.taskId,
            action,
            ticket,
            origin: rawCommand?.origin,
          }));
        } catch {
          valid = false;
        }
        if (!valid) {
          return { ok: false, code: "TICKET_INVALID", error: STOP_MESSAGES.TICKET_INVALID };
        }
      }
      const state = {
        taskId: command.taskId,
        status: "running",
        command: command.mode === "detail"
          ? { mode: "detail", jobId: command.jobId, sourceJobId: command.sourceJobId, sourceUrl: command.sourceUrl }
          : { keyword: command.keyword, city: command.city, maxPages: command.maxPages, experience: command.experience },
        conversationId: command.conversationId,
        returnUrl: rawCommand.returnUrl,
        pageLog: [],
        pagesLoaded: 0,
        pageAllowance: command.pageAllowance,
        budgetDate: command.budgetDate,
        pagesRead: 0,
        jobs: [],
        sources: { api: 0, dom: 0 },
        skippedWithoutId: 0,
        dailyPagesLeft: null,
        stopReason: null,
        stopMessage: null,
        finishReason: null,
        startedAt: now(),
        updatedAt: now(),
        epoch,
      };
      await save(state);
      running.set(state.taskId, run(state, command));
      return { ok: true, task: publicView(state) };
    }

    /** The task as last persisted; a running task owned by an earlier worker is closed out here. */
    async function status(taskId) {
      const state = await storage.get(KEY_PREFIX + taskId);
      if (!state) return null;
      if (state.status === "running" && state.epoch !== epoch) {
        return publicView(await stopStale(state));
      }
      return publicView(state);
    }

    async function cancel(taskId) {
      if (typeof taskId !== "string" || !taskId) return null;
      rememberCancelled(taskId);
      const task = await status(taskId);
      if (task && task.status !== "running" && !running.has(taskId) && !starting.has(taskId)) {
        cancelled.delete(taskId);
      }
      return task;
    }

    /**
     * Called once when the worker starts: closes tasks a previous worker left running, drops old
     * ones and earlier days' page counts, and removes a capture hook an interrupted task left
     * registered. Queued with starts, so it cannot remove the hook of a task that starts meanwhile.
     */
    function recoverStaleTasks() {
      const result = startQueue.then(recoverNow);
      startQueue = result.catch(() => undefined);
      return result;
    }

    async function recoverNow() {
      await quietly(() => browser.disarmApiCapture());
      const todayKey = DAILY_PREFIX + today();
      for (const key of await daily.keys()) {
        if (key.startsWith(DAILY_PREFIX) && key !== todayKey) await daily.remove(key);
      }
      for (const state of await allTasks()) {
        if (now() - state.updatedAt > RETENTION_MS && state.status !== "running") {
          await storage.remove(KEY_PREFIX + state.taskId);
          if (!running.has(state.taskId) && !starting.has(state.taskId)) {
            cancelled.delete(state.taskId);
          }
        } else if (state.status === "running" && state.epoch !== epoch) {
          await stopStale(state);
        }
      }
    }

    function subscribe(taskId, listener) {
      if (!listeners.has(taskId)) listeners.set(taskId, new Set());
      listeners.get(taskId).add(listener);
      return () => {
        const set = listeners.get(taskId);
        if (!set) return;
        set.delete(listener);
        if (set.size === 0) listeners.delete(taskId);
      };
    }

    /** Resolves when this worker's run of the task has finished; for tests and shutdown. */
    function whenSettled(taskId) {
      return running.get(taskId) || Promise.resolve();
    }

    async function run(state, command) {
      try {
        if (!(await browser.hasBossPermission())) throw new CollectStop("PERMISSION_REQUIRED");
        await paceDetail(state);
        checkCancelled(state);
        if (command.mode === "detail") {
          if (!(await takeDailyPage(state))) throw new CollectStop("DAILY_LIMIT");
          await progress(state, "opening");
          checkCancelled(state);
          const tabId = await browser.openTab(command.sourceUrl, command.conversationId);
          state.tabId = tabId;
          await storage.set(DETAIL_LAST_OPENED_KEY, now());
          const loaded = await browser.waitForLoad(tabId, LOAD_TIMEOUT_MS);
          await updateBanner(state);
          const blocker = list.blockerFromUrl(loaded.url);
          if (blocker) throw new CollectStop(blocker);
          if (loaded.url.split("?")[0].split("#")[0] !== command.sourceUrl) {
            throw new CollectStop("DETAIL_UNAVAILABLE");
          }
          checkCancelled(state);
          await progress(state, "verifying");
          const detail = await browser.readDetail(tabId);
          if (detail?.blocked === "CAPTCHA" || detail?.blocked === "BOSS_NOT_LOGGED_IN") {
            throw new CollectStop(detail.blocked);
          }
          if (!detail?.job || detail.job.sourceJobId !== command.sourceJobId
              || detail.job.sourceUrl !== command.sourceUrl
              || detail.job.description.length < 60) {
            throw new CollectStop("DETAIL_UNAVAILABLE");
          }
          checkCancelled(state);
          state.jobs = [{ ...detail.job, captureSource: "dom" }];
          state.sources.dom = 1;
          state.pagesRead = 1;
          await save(state);
          return await finish(state, "DETAIL_READ");
        }
        if (!(await takeDailyPage(state))) throw new CollectStop("DAILY_LIMIT");
        // Best effort: without the hook every page is simply read from the DOM.
        await quietly(() => browser.armApiCapture());
        await progress(state, "opening");
        checkCancelled(state);
        const tabId = await browser.openTab(search.buildSearchUrl(command), command.conversationId);
        state.tabId = tabId;
        await storage.set(DETAIL_LAST_OPENED_KEY, now());
        const loaded = await browser.waitForLoad(tabId, LOAD_TIMEOUT_MS);
        await updateBanner(state);
        const urlBlocker = list.blockerFromUrl(loaded.url);
        if (urlBlocker) throw new CollectStop(urlBlocker);
        if (!search.isBossUrl(loaded.url)) throw new CollectStop("UNEXPECTED_PAGE");
        checkCancelled(state);

        await progress(state, "reading", { page: 1 });
        let snapshot = await browser.readPage(tabId, "read", { waitMs: FIRST_READ_WAIT_MS });
        checkCancelled(state);
        if (snapshot.state.kind === "blocked") throw new CollectStop(snapshot.state.code);
        if (snapshot.state.kind === "empty") return await finish(state, "NO_RESULTS");
        if (snapshot.state.kind !== "ready") throw new CollectStop("STRUCTURE_CHANGED");
        let cardCount = snapshot.state.cardCount;
        await merge(state, snapshot, 1);

        for (let page = 2; page <= command.maxPages; page += 1) {
          if (state.jobs.length >= search.LIMITS.maxJobs) return await finish(state, "MAX_JOBS");
          const delayMs = search.pageDelayMs(random);
          await progress(state, "waiting", { page, delayMs });
          await sleep(delayMs);
          checkCancelled(state);
          if (!(await takeDailyPage(state))) return await finish(state, "DAILY_LIMIT");
          await progress(state, "scrolling", { page });
          checkCancelled(state);
          snapshot = await browser.readPage(tabId, "scrollAndWait", { previousCount: cardCount, waitMs: SCROLL_WAIT_MS });
          checkCancelled(state);
          if (snapshot.state.kind === "blocked") throw new CollectStop(snapshot.state.code);
          if (snapshot.state.kind !== "ready" || snapshot.state.cardCount <= cardCount) {
            return await finish(state, "NO_MORE_RESULTS");
          }
          cardCount = snapshot.state.cardCount;
          await merge(state, snapshot, page);
        }
        return await finish(state, state.jobs.length >= search.LIMITS.maxJobs ? "MAX_JOBS" : "MAX_PAGES");
      } catch (reason) {
        // No retries: every stop goes straight back to the caller with what was read so far.
        return await stop(state, reason instanceof CollectStop ? reason.code : "INTERNAL_ERROR");
      } finally {
        // Listeners are dropped by announce(), right after the result event, not here: removing them
        // in finally would lose the result whenever an exit forgets to await finish()/stop().
        cancelled.delete(state.taskId);
        running.delete(state.taskId);
        await quietly(() => browser.disarmApiCapture());
      }
    }

    /** Waits out a random page delay since the previous detail page was opened, if any. */
    async function paceDetail(state) {
      const lastOpened = Number(await storage.get(DETAIL_LAST_OPENED_KEY)) || 0;
      if (!lastOpened) return;
      const waitMs = lastOpened + search.pageDelayMs(random) - now();
      if (waitMs <= 0) return;
      await progress(state, "waiting", { delayMs: waitMs });
      await sleep(waitMs);
      checkCancelled(state);
    }

    async function dailyPagesUsed() {
      return Number(await daily.get(DAILY_PREFIX + today())) || 0;
    }

    /** Takes one page from today's budget; false when it is spent. */
    async function takeDailyPage(state) {
      if (!Number.isInteger(state.pageAllowance) || state.pageAllowance < 1 || state.pagesLoaded >= state.pageAllowance) return false;
      if (typeof state.budgetDate !== "string" || state.budgetDate !== today()) return false;
      const used = await dailyPagesUsed();
      if (used >= search.LIMITS.maxPagesPerDay) {
        state.dailyPagesLeft = 0;
        return false;
      }
      await daily.set(DAILY_PREFIX + today(), used + 1);
      state.pagesLoaded += 1;
      state.dailyPagesLeft = search.LIMITS.maxPagesPerDay - used - 1;
      return true;
    }

    async function merge(state, snapshot, page) {
      const counts = { page, api: 0, dom: 0 };
      const known = new Set(state.jobs.map((job) => job.sourceJobId));
      for (const job of snapshot.jobs) {
        if (state.jobs.length >= search.LIMITS.maxJobs) break;
        if (known.has(job.sourceJobId)) continue;
        known.add(job.sourceJobId);
        state.jobs.push(job);
        const source = job.captureSource === "api" ? "api" : "dom";
        state.sources[source] += 1;
        counts[source] += 1;
      }
      // The page re-reports every card it has rendered, so the latest count is the total, not an increment.
      state.skippedWithoutId = Math.max(state.skippedWithoutId, Number(snapshot.skippedWithoutId) || 0);
      state.pagesRead = page;
      state.pageLog.push(counts);
      await save(state);
      await progress(state, "read", { page });
    }

    function checkCancelled(state) {
      if (cancelled.has(state.taskId)) throw new CollectStop("USER_CANCELLED");
    }

    async function finish(state, finishReason) {
      checkCancelled(state);
      state.status = "completed";
      state.finishReason = finishReason;
      await save(state);
      await updateBanner(state);
      announce(state);
      return state;
    }

    async function stop(state, code) {
      state.status = "stopped";
      state.stopReason = code;
      state.stopMessage = Object.hasOwn(STOP_MESSAGES, code) ? STOP_MESSAGES[code] : STOP_MESSAGES.INTERNAL_ERROR;
      await save(state);
      await updateBanner(state);
      announce(state);
      return state;
    }

    async function stopStale(state) {
      state.status = "stopped";
      state.stopReason = "WORKER_RESTARTED";
      state.stopMessage = STOP_MESSAGES.WORKER_RESTARTED;
      await save(state);
      await updateBanner(state);
      return state;
    }

    async function save(state) {
      state.updatedAt = now();
      await storage.set(KEY_PREFIX + state.taskId, structuredClone(state));
    }

    async function allTasks() {
      const keys = (await storage.keys()).filter((key) => key.startsWith(KEY_PREFIX));
      const tasks = [];
      for (const key of keys) {
        const state = await storage.get(key);
        if (state) tasks.push(state);
      }
      return tasks;
    }

    async function updateBanner(state) {
      // UI injection is optional: a closed or navigating tab must still yield a final report.
      if (state.tabId != null && browser.showProgress) await quietly(() => browser.showProgress(state.tabId, { ...publicView(state), returnUrl: state.returnUrl }));
    }

    async function progress(state, phase, extra) {
      state.phase = phase;
      await save(state);
      await updateBanner(state);
      emit(state.taskId, { type: "progress", taskId: state.taskId, phase, jobCount: state.jobs.length,
        pageLog: structuredClone(state.pageLog), pagesRead: state.pagesRead, ...extra });
    }

    /** Sends the final result event, then drops the task's listeners: nothing is emitted after it. */
    function announce(state) {
      emit(state.taskId, { type: "result", task: publicView(state) });
      listeners.delete(state.taskId);
    }

    function emit(taskId, event) {
      for (const listener of listeners.get(taskId) || []) {
        try {
          listener(event);
        } catch {
          // A listener whose port has gone away must not stop the task.
        }
      }
    }

    return { cancel, recoverStaleTasks, start, status, subscribe, whenSettled };
  }

  /** Runs a best-effort step whose failure must not end the task. */
  async function quietly(step) {
    try {
      await step();
    } catch {
      // The step's only effect is optional; the task goes on without it.
    }
  }

  function publicView(state) {
    const { epoch: _epoch, tabId: _tabId, returnUrl: _returnUrl, ...view } = state;
    return structuredClone(view);
  }

  return { CollectStop, DAILY_PREFIX, KEY_PREFIX, STOP_MESSAGES, create };
});
