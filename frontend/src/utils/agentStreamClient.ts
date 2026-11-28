/**
 * ============================================================================
 * P16 Agent 标准 SSE 前端订阅 SDK（agentStreamClient.ts）
 * ----------------------------------------------------------------------------
 * 适配 P15 定义的六类事件（meta / chunk / tool_call / tool_result / completion / error），
 * 以及 P30 增补的 tool_detail（默认关闭，开启后回调 onToolDetail）：
 *   1. 逐帧解析 SSE（event: + data:），兼容 CRLF/多行 data/注释心跳；
 *   2. seq 连续性校验：跳号(gap)/重复(duplicate)/回退(backward) 通过 onSeqAnomaly 告警；
 *   3. traceId / sessionId 全链路透传：请求头 X-Trace-Id，响应报文里的 traceId 不匹配计数上报；
 *   4. 空闲超时（默认 120s）自动中断；前端主动 close() 或外部 AbortSignal 触发原生断开；
 *   5. 传输层中断自动重连（默认 1 次，仅在未收到 completion/error 时）；
 *   6. 统一错误载荷：code / type / message / retryable / alertLevel / category 原样透传给上层。
 *
 * 运行环境：浏览器原生 fetch + ReadableStream；Node 18+ 同样可用（便于单测，
 * 测试通过 fetchImpl 注入假响应，不依赖网络与 Ollama）。本文件只使用可擦除的
 * TypeScript 语法（无 enum/namespace/参数属性），可直接被 node --test 加载。
 * ============================================================================
 */

/** 新标准流式接口路径（网关）。 */
export const AGENT_STREAM_ENDPOINT = '/internal/agent/stream/chat';

/** 调试面板接口前缀（P16）。 */
export const AGENT_STREAM_DEBUG_PREFIX = '/internal/stream-debug';

/** 终端状态。 */
export type AgentStreamStatus = 'completed' | 'failed' | 'aborted' | 'timeout' | 'transport';

/** 标准事件名。 */
export type AgentStreamEventName =
  | 'meta'
  | 'chunk'
  | 'tool_call'
  | 'tool_result'
  | 'tool_detail'
  | 'completion'
  | 'error'
  | (string & {});

/** 归一化后的单条事件。 */
export interface AgentStreamEvent {
  event: AgentStreamEventName;
  traceId: string;
  sessionId?: number;
  seq: number;
  code?: number;
  type?: string;
  message?: string;
  data: Record<string, unknown>;
  timestamp?: number;
}

/** 统一的错误载荷（P14 异常码体系）。 */
export interface AgentStreamError {
  code?: number;
  type?: string;
  message?: string;
  retryable?: boolean;
  alertLevel?: string;
  category?: string;
  httpStatus?: number;
}

/** seq 异常。 */
export interface SeqAnomaly {
  kind: 'gap' | 'duplicate' | 'backward';
  expected: number;
  received: number;
}

/** 订阅回调。 */
export interface AgentStreamCallbacks {
  onMeta?: (event: AgentStreamEvent, meta: Record<string, unknown>) => void;
  onChunk?: (text: string, event: AgentStreamEvent) => void;
  onToolCall?: (call: Record<string, unknown>, event: AgentStreamEvent) => void;
  onToolResult?: (result: Record<string, unknown>, event: AgentStreamEvent) => void;
  /** P30：工具明细帧（tool_detail，默认关闭时不会触发）。 */
  onToolDetail?: (detail: Record<string, unknown>, event: AgentStreamEvent) => void;
  onCompletion?: (reply: string, event: AgentStreamEvent) => void;
  onError?: (error: AgentStreamError, event?: AgentStreamEvent) => void;
  onSeqAnomaly?: (anomaly: SeqAnomaly) => void;
  onReconnect?: (attempt: number, reason: string) => void;
  onClose?: (summary: AgentStreamSummary) => void;
}

/** 启动参数。 */
export interface AgentStreamRequest {
  baseUrl?: string;
  endpoint?: string;
  sessionId: number;
  query: string;
  traceId?: string;
  internalToken?: string;
  authToken?: string;
  deviceFingerprint?: string;
  /** 空闲超时（两次事件之间的最大间隔），默认 120000ms。 */
  timeoutMs?: number;
  /** 传输层中断重连次数，默认 1。 */
  maxRetries?: number;
  retryDelayMs?: number;
  signal?: AbortSignal;
  fetchImpl?: (url: string, init?: Record<string, unknown>) => Promise<any>;
  callbacks?: AgentStreamCallbacks;
}

/** 订阅结果摘要。 */
export interface AgentStreamSummary {
  traceId: string;
  sessionId?: number;
  status: AgentStreamStatus;
  reply: string;
  chunks: number;
  chars: number;
  events: number;
  durationMs: number;
  firstEventMs?: number;
  firstChunkMs?: number;
  seqAnomalies: SeqAnomaly[];
  traceMismatches: number;
  retries: number;
  error?: AgentStreamError;
}

/** 单帧解析结果（buffer 续读用）。 */
export interface SseFrameSplit {
  frames: string[];
  rest: string;
}

/**
 * seq 连续性校验器：服务端从 1 开始严格 +1。
 */
export class SequenceValidator {
  expected = 1;
  anomalies: SeqAnomaly[] = [];

  /**
   * 校验并推进期望序号。
   *
   * @param seq 收到的序号
   * @returns 本帧是否连续
   */
  accept(seq: number): boolean {
    if (!Number.isFinite(seq) || seq <= 0) {
      const anomaly: SeqAnomaly = { kind: 'backward', expected: this.expected, received: seq };
      this.anomalies.push(anomaly);
      return false;
    }
    if (seq === this.expected) {
      this.expected += 1;
      return true;
    }
    const kind: SeqAnomaly['kind'] = seq < this.expected ? 'duplicate' : 'gap';
    this.anomalies.push({ kind, expected: this.expected, received: seq });
    if (seq > this.expected) {
      this.expected = seq + 1;
    }
    return false;
  }
}

/**
 * 解析单个 SSE 帧（不含结尾空行）。
 *
 * @param frame 原始帧文本
 * @returns 事件；无 data 或 JSON 非法返回 null
 */
export function parseSseFrame(frame: string): AgentStreamEvent | null {
  if (typeof frame !== 'string' || frame.trim().length === 0) {
    return null;
  }
  let eventName = '';
  const dataLines: string[] = [];
  for (const rawLine of frame.split(/\r?\n/)) {
    const line = rawLine.replace(/\r$/, '');
    if (line.length === 0 || line.startsWith(':')) {
      continue;
    }
    if (line.startsWith('event:')) {
      eventName = line.slice(6).trim();
      continue;
    }
    if (line.startsWith('data:')) {
      dataLines.push(line.slice(5).replace(/^ /, ''));
    }
  }
  if (dataLines.length === 0) {
    return null;
  }
  let payload: any;
  try {
    payload = JSON.parse(dataLines.join('\n'));
  } catch (error) {
    return null;
  }
  if (payload === null || typeof payload !== 'object') {
    return null;
  }
  const event = String(payload.event ?? eventName ?? '').trim();
  if (event.length === 0) {
    return null;
  }
  const seq = Number(payload.seq);
  const result: AgentStreamEvent = {
    event,
    traceId: typeof payload.traceId === 'string' ? payload.traceId : '',
    seq: Number.isFinite(seq) ? seq : 0,
    data: payload.data && typeof payload.data === 'object' ? payload.data : {},
  };
  if (payload.sessionId !== undefined && payload.sessionId !== null) {
    result.sessionId = Number(payload.sessionId);
  }
  if (payload.code !== undefined && payload.code !== null) {
    result.code = Number(payload.code);
  }
  if (typeof payload.type === 'string') {
    result.type = payload.type;
  }
  if (typeof payload.message === 'string') {
    result.message = payload.message;
  }
  if (payload.timestamp !== undefined) {
    result.timestamp = Number(payload.timestamp);
  }
  return result;
}

/**
 * 从缓冲区切出完整帧，返回剩余不完整文本。
 *
 * @param buffer 已解码文本
 * @returns 完整帧 + 残余
 */
export function splitSseFrames(buffer: string): SseFrameSplit {
  const normalized = buffer.replace(/\r\n/g, '\n');
  const parts = normalized.split('\n\n');
  const rest = parts.pop() ?? '';
  return { frames: parts.filter((frame) => frame.trim().length > 0), rest };
}

/**
 * 把 error 事件/异常归一化为错误载荷。
 *
 * @param event error 事件
 * @returns 错误载荷
 */
export function toErrorPayload(event: AgentStreamEvent): AgentStreamError {
  const data = event.data ?? {};
  const payload: AgentStreamError = { message: event.message };
  if (event.code !== undefined) {
    payload.code = event.code;
  }
  if (event.type !== undefined) {
    payload.type = event.type;
  }
  if (typeof data.retryable === 'boolean') {
    payload.retryable = data.retryable;
  }
  if (typeof data.alertLevel === 'string') {
    payload.alertLevel = data.alertLevel;
  }
  if (typeof data.category === 'string') {
    payload.category = data.category;
  }
  return payload;
}

function randomTraceId(): string {
  const cryptoObj: any = (globalThis as any).crypto;
  if (cryptoObj && typeof cryptoObj.randomUUID === 'function') {
    return cryptoObj.randomUUID().replace(/-/g, '');
  }
  return 'fe-' + Math.random().toString(16).slice(2) + Date.now().toString(16);
}

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

/**
 * Agent 标准 SSE 订阅客户端。
 */
export class AgentStreamClient {
  private callbacks: AgentStreamCallbacks;
  private controller: AbortController | null = null;
  private closed = false;

  constructor(callbacks?: AgentStreamCallbacks) {
    this.callbacks = callbacks ?? {};
  }

  /**
   * 主动关闭连接（前端离开页面/会话切换）。会触发服务端断连取消（P15）。
   *
   * @param reason 关闭原因（仅本地记录）
   */
  close(reason = 'client-close'): void {
    this.closed = true;
    if (this.controller) {
      try {
        this.controller.abort(reason);
      } catch (error) {
        /* ignore */
      }
    }
  }

  /**
   * 建立订阅并等待终态。
   *
   * @param request 订阅参数
   * @returns 结果摘要（永不抛出终态错误，错误放在 summary.error）
   */
  async start(request: AgentStreamRequest): Promise<AgentStreamSummary> {
    this.closed = false;
    const callbacks = request.callbacks ?? this.callbacks;
    const traceId = request.traceId && request.traceId.trim().length > 0 ? request.traceId.trim() : randomTraceId();
    const maxRetries = Math.max(0, request.maxRetries ?? 1);
    const startedAt = Date.now();
    const summary: AgentStreamSummary = {
      traceId,
      sessionId: request.sessionId,
      status: 'transport',
      reply: '',
      chunks: 0,
      chars: 0,
      events: 0,
      durationMs: 0,
      seqAnomalies: [],
      traceMismatches: 0,
      retries: 0,
    };
    const validator = new SequenceValidator();

    for (let attempt = 0; attempt <= maxRetries; attempt++) {
      if (this.closed) {
        summary.status = 'aborted';
        break;
      }
      try {
        const result = await this.runOnce(request, traceId, callbacks, validator, summary, startedAt);
        summary.status = result.status;
        if (result.error) {
          summary.error = result.error;
        }
        if (result.status !== 'transport') {
          break;
        }
        if (attempt < maxRetries) {
          summary.retries += 1;
          callbacks.onReconnect?.(attempt + 1, result.error?.message ?? 'transport-error');
          await sleep(Math.max(0, request.retryDelayMs ?? 500));
        }
      } catch (error: any) {
        summary.status = this.classifyFailure(error, callbacks, summary);
        if (summary.status !== 'transport' || attempt >= maxRetries) {
          break;
        }
        summary.retries += 1;
        callbacks.onReconnect?.(attempt + 1, error?.message ?? 'unknown');
        await sleep(Math.max(0, request.retryDelayMs ?? 500));
      }
    }

    summary.seqAnomalies = validator.anomalies;
    summary.durationMs = Date.now() - startedAt;
    callbacks.onClose?.(summary);
    return summary;
  }

  private async runOnce(
    request: AgentStreamRequest,
    traceId: string,
    callbacks: AgentStreamCallbacks,
    validator: SequenceValidator,
    summary: AgentStreamSummary,
    startedAt: number,
  ): Promise<{ status: AgentStreamStatus; error?: AgentStreamError }> {
    const fetchImpl = request.fetchImpl ?? (globalThis as any).fetch;
    if (typeof fetchImpl !== 'function') {
      return { status: 'failed', error: { code: 6199, type: 'UNKNOWN', message: '当前环境没有 fetch 实现' } };
    }
    this.controller = new AbortController();
    const composite = request.signal
      ? (AbortSignal as any).any
        ? (AbortSignal as any).any([this.controller.signal, request.signal])
        : this.controller.signal
      : this.controller.signal;

    const baseUrl = (request.baseUrl ?? '').replace(/\/+$/, '');
    const endpoint = request.endpoint ?? AGENT_STREAM_ENDPOINT;
    const url =
      baseUrl +
      endpoint +
      `?sessionId=${encodeURIComponent(String(request.sessionId))}&query=${encodeURIComponent(request.query ?? '')}`;
    const headers: Record<string, string> = {
      Accept: 'text/event-stream',
      'Cache-Control': 'no-cache',
      'X-Trace-Id': traceId,
    };
    if (request.internalToken) {
      headers['X-Internal-Token'] = request.internalToken;
    }
    if (request.authToken) {
      headers['X-Auth-Token'] = request.authToken;
    }
    if (request.deviceFingerprint) {
      headers['X-Device-Fingerprint'] = request.deviceFingerprint;
    }

    const idleTimeoutMs = Math.max(100, request.timeoutMs ?? 120000);
    let idleTimer: any = null;
    let timedOut = false;
    const armIdleTimer = () => {
      if (idleTimer) {
        clearTimeout(idleTimer);
      }
      idleTimer = setTimeout(() => {
        timedOut = true;
        try {
          this.controller?.abort('idle-timeout');
        } catch (error) {
          /* ignore */
        }
      }, idleTimeoutMs);
    };

    let terminal: AgentStreamStatus | null = null;
    let streamError: AgentStreamError | undefined;
    try {
      armIdleTimer();
      const response = await fetchImpl(url, {
        method: 'GET',
        headers,
        signal: composite,
      });
      if (!response || !response.ok) {
        const status = response && typeof response.status === 'number' ? response.status : 0;
        let body = '';
        try {
          body = response && typeof response.text === 'function' ? await response.text() : '';
        } catch (error) {
          body = '';
        }
        const failure: AgentStreamError = {
          httpStatus: status,
          code: 6199,
          type: 'HTTP_ERROR',
          message: body && body.length > 0 ? body.slice(0, 300) : `HTTP ${status}`,
        };
        callbacks.onError?.(failure);
        return { status: 'failed', error: failure };
      }

      const bodyAny: any = response.body;
      if (!bodyAny || typeof bodyAny.getReader !== 'function') {
        const failure: AgentStreamError = { code: 6199, type: 'UNKNOWN', message: '响应不支持流式读取' };
        callbacks.onError?.(failure);
        return { status: 'failed', error: failure };
      }

      const reader = bodyAny.getReader();
      const decoder = new TextDecoder('utf-8');
      let buffer = '';
      try {
        while (terminal === null) {
          const chunk = await reader.read();
          if (chunk.done) {
            break;
          }
          armIdleTimer();
          buffer += decoder.decode(chunk.value, { stream: true });
          const split = splitSseFrames(buffer);
          buffer = split.rest;
          for (const frame of split.frames) {
            const event = parseSseFrame(frame);
            if (!event) {
              continue;
            }
            if (summary.firstEventMs === undefined) {
              summary.firstEventMs = Date.now() - startedAt;
            }
            summary.events += 1;
            if (event.traceId && event.traceId !== traceId) {
              summary.traceMismatches += 1;
            }
            if (!validator.accept(event.seq)) {
              callbacks.onSeqAnomaly?.(validator.anomalies[validator.anomalies.length - 1]);
            }
            const status = this.dispatch(event, callbacks, summary);
            if (status) {
              terminal = status;
              if (event.event === 'error') {
                streamError = toErrorPayload(event);
              }
              break;
            }
          }
          if (terminal !== null) {
            try {
              await reader.cancel('terminal-event');
            } catch (error) {
              /* ignore */
            }
          }
        }
      } catch (streamFailure) {
        if (timedOut) {
          const failure: AgentStreamError = {
            code: 6101,
            type: 'TIMEOUT',
            message: `空闲超时（${idleTimeoutMs}ms 未收到事件），已中断`,
            retryable: true,
          };
          callbacks.onError?.(failure);
          return { status: 'timeout', error: failure };
        }
        if (this.closed) {
          return { status: 'aborted', error: { code: 6101, type: 'ABORTED', message: '客户端主动关闭' } };
        }
        throw streamFailure;
      } finally {
        try {
          reader.releaseLock();
        } catch (error) {
          /* ignore */
        }
      }

      if (terminal !== null) {
        return { status: terminal, error: streamError };
      }
      if (timedOut) {
        const failure: AgentStreamError = {
          code: 6101,
          type: 'TIMEOUT',
          message: `空闲超时（${idleTimeoutMs}ms 未收到事件），已中断`,
          retryable: true,
        };
        callbacks.onError?.(failure);
        return { status: 'timeout', error: failure };
      }
      // 连接正常关闭但未收到 completion/error：视为传输层中断，交由重连逻辑处理
      const failure: AgentStreamError = {
        code: 6199,
        type: 'STREAM_INCOMPLETE',
        message: '连接已关闭但未收到 completion/error 终态事件',
        retryable: true,
      };
      callbacks.onError?.(failure);
      return { status: 'transport', error: failure };
    } finally {
      if (idleTimer) {
        clearTimeout(idleTimer);
      }
    }
  }

  /**
   * 分发单条事件；返回终态（completion/error）或 null。
   */
  private dispatch(
    event: AgentStreamEvent,
    callbacks: AgentStreamCallbacks,
    summary: AgentStreamSummary,
  ): AgentStreamStatus | null {
    const data = event.data ?? {};
    switch (event.event) {
      case 'meta':
        callbacks.onMeta?.(event, data);
        return null;
      case 'chunk': {
        const text = typeof data.text === 'string' ? data.text : '';
        summary.chunks += 1;
        summary.chars += text.length;
        summary.reply += text;
        if (summary.firstChunkMs === undefined) {
          summary.firstChunkMs = Date.now() - (event.timestamp ?? Date.now());
        }
        callbacks.onChunk?.(text, event);
        return null;
      }
      case 'tool_call':
        callbacks.onToolCall?.(data, event);
        return null;
      case 'tool_result':
        callbacks.onToolResult?.(data, event);
        return null;
      case 'tool_detail':
        callbacks.onToolDetail?.(data, event);
        return null;
      case 'completion': {
        const reply = typeof data.reply === 'string' ? data.reply : summary.reply;
        summary.reply = reply;
        summary.chars = Math.max(summary.chars, reply.length);
        callbacks.onCompletion?.(reply, event);
        return 'completed';
      }
      case 'error': {
        const payload = toErrorPayload(event);
        summary.error = payload;
        callbacks.onError?.(payload, event);
        return 'failed';
      }
      default:
        return null;
    }
  }

  private classifyFailure(error: any, callbacks: AgentStreamCallbacks, summary: AgentStreamSummary): AgentStreamStatus {
    const name = error && error.name ? String(error.name) : '';
    const aborted = name === 'AbortError' || name === 'TimeoutError';
    const failure: AgentStreamError = {
      code: aborted ? 6101 : 6199,
      type: aborted ? 'ABORTED' : 'TRANSPORT_ERROR',
      message: error && error.message ? String(error.message) : String(error),
      retryable: !aborted,
    };
    if (this.closed) {
      failure.type = 'ABORTED';
      failure.message = '客户端主动关闭';
      summary.error = failure;
      return 'aborted';
    }
    callbacks.onError?.(failure);
    summary.error = failure;
    return aborted ? 'timeout' : 'transport';
  }
}

/**
 * 便捷方法：一次性订阅（内部创建 client，终态后自动结束）。
 *
 * @param request 订阅参数
 * @returns 摘要
 */
export function runAgentStream(request: AgentStreamRequest): Promise<AgentStreamSummary> {
  const client = new AgentStreamClient();
  return client.start(request);
}