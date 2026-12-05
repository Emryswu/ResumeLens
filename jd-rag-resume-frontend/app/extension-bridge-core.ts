export const EXTENSION_BRIDGE_CHANNEL = "resumelens-browser-extension-v1";
export const BRIDGE_NONCE_MIN_LENGTH = 16;
export const BRIDGE_NONCE_MAX_LENGTH = 128;

export type ApiRequester = <T>(path: string, init?: RequestInit) => Promise<T>;

export type ExtensionBridgeRequest = {
  channel: typeof EXTENSION_BRIDGE_CHANNEL;
  direction: "request";
  requestId: string;
  action: "prepare" | "latestAnalysis" | "analyze" | "getAnalysis";
  payload?: unknown;
  nonce?: string;
};

export type ExtensionBridgeHandshake = {
  channel: typeof EXTENSION_BRIDGE_CHANNEL;
  direction: "handshake";
  nonce: string;
};

export type ExtensionBridgeHandshakeAck = {
  channel: typeof EXTENSION_BRIDGE_CHANNEL;
  direction: "handshake-ack";
  nonce: string;
};

export type ExtensionBridgeReady = {
  channel: typeof EXTENSION_BRIDGE_CHANNEL;
  direction: "bridge-ready";
};

export type ExtensionBridgeDisconnect = {
  channel: typeof EXTENSION_BRIDGE_CHANNEL;
  direction: "bridge-disconnect";
  nonce: string;
};

export type ExtensionBridgeResponse = {
  channel: typeof EXTENSION_BRIDGE_CHANNEL;
  direction: "response";
  requestId: string;
  ok: boolean;
  result?: unknown;
  error?: string;
};

export type BridgeMessageTarget = {
  location: { origin: string };
  postMessage: (message: unknown, targetOrigin: string) => void;
  addEventListener: (type: "message", listener: (event: MessageEvent) => void) => void;
  removeEventListener: (type: "message", listener: (event: MessageEvent) => void) => void;
};

type SourceIdentity = {
  sourcePlatform: string;
  sourceJobId: string;
};

type LatestAnalysisPayload = {
  resumeId: number;
  jobDescriptionId: number;
};

type PageData<T> = { content: T[] };
type JobSourceLookup<T> = { found: boolean; job: T | null };

export async function dispatchExtensionBridgeRequest(
  request: ExtensionBridgeRequest,
  requestApi: ApiRequester,
): Promise<unknown> {
  switch (request.action) {
    case "prepare": {
      const source = sourceIdentity(request.payload);
      const query = new URLSearchParams(source).toString();
      const [resumePage, lookup] = await Promise.all([
        requestApi<PageData<unknown>>("/api/resumes?size=50"),
        requestApi<JobSourceLookup<unknown>>(`/api/job-descriptions/source?${query}`),
      ]);
      return {
        resumes: resumePage.content.map(resumeForExtension),
        existingJob: lookup.found && lookup.job ? jobForExtension(lookup.job) : null,
      };
    }
    case "latestAnalysis": {
      const payload = latestAnalysisPayload(request.payload);
      const query = new URLSearchParams({
        resumeId: String(payload.resumeId),
        jobDescriptionId: String(payload.jobDescriptionId),
      });
      const analysis = await requestApi<unknown>(`/api/analysis-histories/latest?${query}`);
      return analysis == null ? null : analysisForExtension(analysis);
    }
    case "analyze": {
      const response = await requestApi<unknown>("/api/browser-extension/analyze", {
        method: "POST",
        body: JSON.stringify(objectPayload(request.payload, "分析参数不能为空")),
      });
      return analyzeResponseForExtension(response);
    }
    case "getAnalysis": {
      const payload = objectPayload(request.payload, "分析记录参数不能为空");
      const id = positiveId(payload.id, "analysis id");
      return analysisForExtension(await requestApi<unknown>(`/api/analysis-histories/${id}`));
    }
  }
}

function resumeForExtension(value: unknown) {
  const resume = objectPayload(value, "简历响应格式不正确");
  return pick(resume, ["id", "title", "candidateName"]);
}

function jobForExtension(value: unknown) {
  const job = objectPayload(value, "岗位响应格式不正确");
  return pick(job, ["id", "title"]);
}

function analysisForExtension(value: unknown) {
  const analysis = objectPayload(value, "分析响应格式不正确");
  return pick(analysis, [
    "id",
    "resumeId",
    "jobDescriptionId",
    "matchScore",
    "status",
    "summary",
    "strengths",
    "missingSkills",
    "improvementSuggestions",
    "interviewQuestions",
    "createdAt",
  ]);
}

function analyzeResponseForExtension(value: unknown) {
  const response = objectPayload(value, "扩展分析响应格式不正确");
  return {
    job: jobForExtension(response.job),
    analysis: analysisForExtension(response.analysis),
    existingJob: response.existingJob === true,
    contentChanged: response.contentChanged === true,
    reusedAnalysis: response.reusedAnalysis === true,
  };
}

function pick(value: Record<string, unknown>, keys: string[]) {
  return Object.fromEntries(keys.map((key) => [key, value[key]]));
}

export function isValidBridgeNonce(value: unknown): value is string {
  return typeof value === "string"
    && value.trim().length === value.length
    && value.length >= BRIDGE_NONCE_MIN_LENGTH
    && value.length <= BRIDGE_NONCE_MAX_LENGTH;
}

export function isExtensionBridgeHandshake(value: unknown): value is ExtensionBridgeHandshake {
  if (!value || typeof value !== "object") return false;
  const item = value as Record<string, unknown>;
  return item.channel === EXTENSION_BRIDGE_CHANNEL
    && item.direction === "handshake"
    && isValidBridgeNonce(item.nonce);
}

/**
 * Installs a one-time MessagePort + nonce bridge on `target`.
 * Only the first valid same-origin handshake locks a `(nonce, port)` pair;
 * page-level `window.postMessage` requests and subsequent handshakes are ignored.
 * Cleanup signals disconnect over the authenticated `MessagePort` before closing it
 * so a remounted bridge on the same page can cleanly re-handshake.
 */
export function installExtensionBridge(
  target: BridgeMessageTarget,
  requestApi: ApiRequester,
): () => void {
  let lockedNonce: string | null = null;
  let lockedPort: MessagePort | null = null;
  let disposed = false;

  const postPortResponse = (
    port: MessagePort,
    requestId: string,
    response: Pick<ExtensionBridgeResponse, "ok" | "result" | "error">,
  ) => {
    port.postMessage({
      channel: EXTENSION_BRIDGE_CHANNEL,
      direction: "response",
      requestId,
      ...response,
    } satisfies ExtensionBridgeResponse);
  };

  const onPortMessage = (event: MessageEvent) => {
    if (disposed || !lockedNonce || !lockedPort) return;
    const data = event.data;
    if (!data || typeof data !== "object") return;
    if ((data as { nonce?: unknown }).nonce !== lockedNonce) return;
    if (!isExtensionBridgeRequest(data)) return;

    const activePort = lockedPort;
    const request = data;
    void dispatchExtensionBridgeRequest(request, requestApi)
      .then((result) => {
        if (!disposed && lockedPort === activePort) {
          postPortResponse(activePort, request.requestId, { ok: true, result });
        }
      })
      .catch((reason) => {
        if (!disposed && lockedPort === activePort) {
          postPortResponse(activePort, request.requestId, {
            ok: false,
            error: reason instanceof Error ? reason.message : "ResumeLens 请求失败",
          });
        }
      });
  };

  const onWindowMessage = (event: MessageEvent) => {
    if (disposed) return;
    if (event.source !== (target as unknown) || event.origin !== target.location.origin) return;
    if (lockedPort !== null) return;
    if (!isExtensionBridgeHandshake(event.data)) return;
    const port = event.ports?.[0];
    if (!port || typeof port.postMessage !== "function") return;

    lockedNonce = event.data.nonce;
    lockedPort = port;
    port.onmessage = onPortMessage;
    port.postMessage({
      channel: EXTENSION_BRIDGE_CHANNEL,
      direction: "handshake-ack",
      nonce: lockedNonce,
    } satisfies ExtensionBridgeHandshakeAck);
  };

  target.addEventListener("message", onWindowMessage);
  target.postMessage(
    { channel: EXTENSION_BRIDGE_CHANNEL, direction: "bridge-ready" } satisfies ExtensionBridgeReady,
    target.location.origin,
  );

  return () => {
    disposed = true;
    target.removeEventListener("message", onWindowMessage);
    if (lockedPort) {
      if (lockedNonce) {
        try {
          lockedPort.postMessage({
            channel: EXTENSION_BRIDGE_CHANNEL,
            direction: "bridge-disconnect",
            nonce: lockedNonce,
          } satisfies ExtensionBridgeDisconnect);
        } catch {
          // Ignore errors if the port is already closed or detached.
        }
      }
      lockedPort.onmessage = null;
      lockedPort.close?.();
      lockedPort = null;
    }
    lockedNonce = null;
  };
}

export function isExtensionBridgeRequest(value: unknown): value is ExtensionBridgeRequest {
  if (!value || typeof value !== "object") return false;
  const item = value as Record<string, unknown>;
  return item.channel === EXTENSION_BRIDGE_CHANNEL
    && item.direction === "request"
    && typeof item.requestId === "string"
    && item.requestId.length > 0
    && item.requestId.length <= 100
    && ["prepare", "latestAnalysis", "analyze", "getAnalysis"].includes(String(item.action));
}

function sourceIdentity(value: unknown): SourceIdentity {
  const payload = objectPayload(value, "岗位来源参数不能为空");
  const sourcePlatform = stringValue(payload.sourcePlatform, "sourcePlatform", 32);
  const sourceJobId = stringValue(payload.sourceJobId, "sourceJobId", 160);
  return { sourcePlatform, sourceJobId };
}

function latestAnalysisPayload(value: unknown): LatestAnalysisPayload {
  const payload = objectPayload(value, "历史分析参数不能为空");
  return {
    resumeId: positiveId(payload.resumeId, "resume id"),
    jobDescriptionId: positiveId(payload.jobDescriptionId, "job description id"),
  };
}

function objectPayload(value: unknown, message: string): Record<string, unknown> {
  if (!value || typeof value !== "object" || Array.isArray(value)) throw new Error(message);
  return value as Record<string, unknown>;
}

function stringValue(value: unknown, name: string, maxLength: number) {
  const text = typeof value === "string" ? value.trim() : "";
  if (!text || text.length > maxLength) throw new Error(`${name} 格式不正确`);
  return text;
}

function positiveId(value: unknown, name: string) {
  const id = Number(value);
  if (!Number.isSafeInteger(id) || id <= 0) throw new Error(`${name} 格式不正确`);
  return id;
}
