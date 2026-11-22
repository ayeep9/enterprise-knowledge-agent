import test from 'node:test';
import assert from 'node:assert/strict';
import {
  AGENT_STREAM_ENDPOINT,
  AgentStreamClient,
  SequenceValidator,
  parseSseFrame,
  splitSseFrames,
  toErrorPayload,
} from '../src/utils/agentStreamClient.ts';

const encoder = new TextEncoder();

function frame(event, payload) {
  return `event:${event}\ndata:${JSON.stringify({ event, ...payload })}\n\n`;
}

function streamResponse(frames, options = {}) {
  const body = new ReadableStream({
    start(controller) {
      for (const item of frames) {
        controller.enqueue(encoder.encode(item));
      }
      if (options.close !== false) {
        controller.close();
      }
    },
  });
  return { ok: true, status: 200, body, text: async () => '' };
}

function hangingResponse(signal) {
  const body = new ReadableStream({
    start(controller) {
      if (signal) {
        signal.addEventListener('abort', () => {
          const error = new Error('aborted');
          error.name = 'AbortError';
          try {
            controller.error(error);
          } catch (ignore) {
            /* ignore */
          }
        });
      }
    },
  });
  return { ok: true, status: 200, body, text: async () => '' };
}

test('parseSseFrame 解析标准帧并保留 traceId/sessionId/code', () => {
  const event = parseSseFrame(
    'event:error\ndata:{"event":"error","traceId":"t-1","sessionId":9,"seq":3,"code":6105,' +
      '"type":"MODEL_UNAVAILABLE","message":"模型不可用","data":{"retryable":true,"alertLevel":"P1"}}',
  );
  assert.equal(event.event, 'error');
  assert.equal(event.traceId, 't-1');
  assert.equal(event.sessionId, 9);
  assert.equal(event.seq, 3);
  assert.equal(event.code, 6105);
  assert.equal(event.type, 'MODEL_UNAVAILABLE');
  assert.equal(toErrorPayload(event).retryable, true);
  assert.equal(toErrorPayload(event).alertLevel, 'P1');
});

test('parseSseFrame 兼容 CRLF、注释心跳与多行 data', () => {
  const raw = ': ping\r\nevent:chunk\r\ndata: {"event":"chunk",\r\ndata: "traceId":"t","seq":2,"data":{"text":"你"}}';
  const event = parseSseFrame(raw);
  assert.equal(event.event, 'chunk');
  assert.equal(event.data.text, '你');
  assert.equal(event.seq, 2);
});

test('parseSseFrame 非法 JSON/空帧返回 null', () => {
  assert.equal(parseSseFrame(''), null);
  assert.equal(parseSseFrame('event:chunk'), null);
  assert.equal(parseSseFrame('data:{not-json'), null);
  assert.equal(parseSseFrame('data:{"data":{}}'), null);
});

test('splitSseFrames 只切完整帧并保留残余', () => {
  const split = splitSseFrames(frame('meta', { traceId: 't', seq: 1 }) + 'event:chunk\ndata:{"event":"chunk"');
  assert.equal(split.frames.length, 1);
  assert.ok(split.rest.startsWith('event:chunk'));
});

test('SequenceValidator 识别连续、跳号、重复与回退', () => {
  const validator = new SequenceValidator();
  assert.equal(validator.accept(1), true);
  assert.equal(validator.accept(2), true);
  assert.equal(validator.accept(4), false);
  assert.deepEqual(validator.anomalies[0], { kind: 'gap', expected: 3, received: 4 });
  assert.equal(validator.expected, 5);
  assert.equal(validator.accept(5), true);
  assert.equal(validator.accept(5), false);
  assert.deepEqual(validator.anomalies[1], { kind: 'duplicate', expected: 6, received: 5 });
});

test('AgentStreamClient 完整流：事件分发、traceId 透传、摘要统计', async () => {
  const seen = [];
  let capturedInit = null;
  const fetchImpl = async (url, init) => {
    capturedInit = init;
    assert.ok(url.includes(AGENT_STREAM_ENDPOINT));
    assert.ok(url.includes('sessionId=9'));
    assert.ok(url.includes('query=%E4%BD%A0%E5%A5%BD'));
    return streamResponse([
      frame('meta', { traceId: 'trace-fixed', sessionId: 9, seq: 1, data: { model: 'qwen3-4b' } }),
      frame('chunk', { traceId: 'trace-fixed', sessionId: 9, seq: 2, data: { text: '你好' } }),
      frame('chunk', { traceId: 'trace-fixed', sessionId: 9, seq: 3, data: { text: '世界' } }),
      frame('completion', {
        traceId: 'trace-fixed',
        sessionId: 9,
        seq: 4,
        data: { reply: '你好世界', chars: 4 },
      }),
    ]);
  };
  const client = new AgentStreamClient();
  const summary = await client.start({
    baseUrl: 'http://127.0.0.1:18180',
    sessionId: 9,
    query: '你好',
    traceId: 'trace-fixed',
    traceIdHeader: undefined,
    authToken: 'tk',
    fetchImpl,
    callbacks: {
      onMeta: (event, meta) => seen.push(['meta', meta.model]),
      onChunk: (text) => seen.push(['chunk', text]),
      onCompletion: (reply) => seen.push(['completion', reply]),
      onClose: () => seen.push(['close']),
    },
  });

  assert.equal(summary.status, 'completed');
  assert.equal(summary.reply, '你好世界');
  assert.equal(summary.chunks, 2);
  assert.equal(summary.chars, 4);
  assert.equal(summary.events, 4);
  assert.equal(summary.seqAnomalies.length, 0);
  assert.equal(summary.traceMismatches, 0);
  assert.deepEqual(seen, [
    ['meta', 'qwen3-4b'],
    ['chunk', '你好'],
    ['chunk', '世界'],
    ['completion', '你好世界'],
    ['close'],
  ]);
  assert.equal(capturedInit.headers['X-Trace-Id'], 'trace-fixed');
  assert.equal(capturedInit.headers['X-Auth-Token'], 'tk');
  assert.equal(capturedInit.headers.Accept, 'text/event-stream');
});

test('AgentStreamClient error 事件透传 code/type/retryable/alertLevel', async () => {
  let captured = null;
  const summary = await new AgentStreamClient().start({
    sessionId: 1,
    query: 'q',
    maxRetries: 0,
    fetchImpl: async () =>
      streamResponse([
        frame('meta', { traceId: 't', seq: 1, data: {} }),
        frame('error', {
          traceId: 't',
          sessionId: 1,
          seq: 2,
          code: 6105,
          type: 'MODEL_UNAVAILABLE',
          message: '模型不可用',
          data: { retryable: true, alertLevel: 'P1', category: 'MODEL' },
        }),
      ]),
    callbacks: {
      onError: (error) => {
        captured = error;
      },
    },
  });

  assert.equal(summary.status, 'failed');
  assert.equal(summary.error.code, 6105);
  assert.equal(summary.error.type, 'MODEL_UNAVAILABLE');
  assert.equal(summary.error.retryable, true);
  assert.equal(captured.alertLevel, 'P1');
  assert.equal(captured.category, 'MODEL');
});

test('AgentStreamClient 跳号通过 onSeqAnomaly 告警但继续消费', async () => {
  const anomalies = [];
  const summary = await new AgentStreamClient().start({
    sessionId: 1,
    query: 'q',
    maxRetries: 0,
    fetchImpl: async () =>
      streamResponse([
        frame('meta', { traceId: 't', seq: 1, data: {} }),
        frame('chunk', { traceId: 't', seq: 3, data: { text: '跳号' } }),
        frame('completion', { traceId: 't', seq: 4, data: { reply: '跳号' } }),
      ]),
    callbacks: { onSeqAnomaly: (anomaly) => anomalies.push(anomaly) },
  });

  assert.equal(summary.status, 'completed');
  assert.equal(anomalies.length, 1);
  assert.equal(anomalies[0].kind, 'gap');
  assert.equal(anomalies[0].expected, 2);
  assert.equal(anomalies[0].received, 3);
});

test('AgentStreamClient traceId 不匹配计数上报', async () => {
  const summary = await new AgentStreamClient().start({
    sessionId: 1,
    query: 'q',
    traceId: 'client-trace',
    maxRetries: 0,
    fetchImpl: async () =>
      streamResponse([
        frame('meta', { traceId: 'server-other', seq: 1, data: {} }),
        frame('completion', { traceId: 'server-other', seq: 2, data: { reply: 'x' } }),
      ]),
  });
  assert.equal(summary.traceMismatches, 2);
});

test('AgentStreamClient 空闲超时中断并返回 6101', async () => {
  const summary = await new AgentStreamClient().start({
    sessionId: 1,
    query: 'q',
    timeoutMs: 120,
    maxRetries: 0,
    fetchImpl: async (url, init) => hangingResponse(init.signal),
  });
  assert.equal(summary.status, 'timeout');
  assert.equal(summary.error.code, 6101);
});

test('AgentStreamClient close() 触发 aborted 并停止消费', async () => {
  const client = new AgentStreamClient();
  const pending = client.start({
    sessionId: 1,
    query: 'q',
    maxRetries: 0,
    fetchImpl: async (url, init) => hangingResponse(init.signal),
  });
  setTimeout(() => client.close(), 30);
  const summary = await pending;
  assert.equal(summary.status, 'aborted');
});

test('AgentStreamClient 传输层中断自动重连一次', async () => {
  const reconnects = [];
  let calls = 0;
  const summary = await new AgentStreamClient().start({
    sessionId: 1,
    query: 'q',
    maxRetries: 1,
    retryDelayMs: 10,
    fetchImpl: async () => {
      calls += 1;
      if (calls === 1) {
        return streamResponse([]); // 连接关闭但无终态 → transport
      }
      return streamResponse([
        frame('meta', { traceId: 't', seq: 1, data: {} }),
        frame('completion', { traceId: 't', seq: 2, data: { reply: '重连成功' } }),
      ]);
    },
    callbacks: { onReconnect: (attempt, reason) => reconnects.push([attempt, reason]) },
  });

  assert.equal(calls, 2);
  assert.equal(summary.retries, 1);
  assert.equal(summary.status, 'completed');
  assert.equal(summary.reply, '重连成功');
  assert.equal(reconnects.length, 1);
  assert.equal(reconnects[0][0], 1);
});

test('AgentStreamClient HTTP 非 2xx 直接失败且不重连', async () => {
  let calls = 0;
  const summary = await new AgentStreamClient().start({
    sessionId: 1,
    query: 'q',
    maxRetries: 2,
    fetchImpl: async () => {
      calls += 1;
      return {
        ok: false,
        status: 503,
        body: null,
        text: async () => '{"code":6501,"message":"旧流式接口已关闭"}',
      };
    },
  });
  assert.equal(calls, 1);
  assert.equal(summary.status, 'failed');
  assert.equal(summary.error.httpStatus, 503);
});
