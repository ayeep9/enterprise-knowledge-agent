'use strict';
/* ============================================================
 * 企业私有知识库 Agent 前端逻辑（原生 JS，无框架/无 CDN）
 * 与后端契约 §6 逐字段对齐：
 *   - 统一响应 {code, message, data}，code!==0 视为错误
 *   - 所有请求携带请求头 X-User-Id（@Deprecated 兼容头；P1 起服务端优先
 *     识别 X-Auth-Token，本页保持 demo 登录态不变，后续可接 /api/auth/login 换 token）
 *   - P1 起不再带 ?userId= 查询参数（服务端已移除该入口）
 *   - 对话流式走 GET /api/chat/stream，SSE 三事件 step/delta/done + [DONE]
 * ============================================================ */

/* ---------------- 全局状态 ---------------- */
const state = {
  user: 'alice',          // 当前登录用户（演示鉴权）
  currentSessionId: null, // 当前选中会话
  sessions: [],           // 会话缓存
  streaming: false,       // 是否正在流式输出
};

const $ = (sel) => document.querySelector(sel);

/* HTML 转义，防止内容注入 */
function esc(s) {
  return String(s == null ? '' : s)
    .replace(/&/g, '&amp;').replace(/</g, '&lt;')
    .replace(/>/g, '&gt;').replace(/"/g, '&quot;');
}

/* 时间戳格式化（兼容毫秒/秒、ISO 字符串） */
function fmtTime(t) {
  if (!t) return '-';
  const d = typeof t === 'number' ? new Date(t < 1e12 ? t * 1000 : t) : new Date(t);
  if (isNaN(d.getTime())) return String(t);
  const p = (n) => String(n).padStart(2, '0');
  return `${d.getMonth() + 1}-${d.getDate()} ${p(d.getHours())}:${p(d.getMinutes())}`;
}

function truncate(s, n = 60) {
  s = String(s || '');
  return s.length > n ? s.slice(0, n) + '…' : s;
}

/* ---------------- 轻量 toast ---------------- */
let toastTimer = null;
function toast(msg, type = 'error') {
  const el = $('#toast');
  el.textContent = msg;
  el.className = 'toast show' + (type === 'ok' ? ' ok' : '');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { el.className = 'toast'; }, 2600);
}

/* ---------------- 统一请求封装 ----------------
 * 自动注入 X-User-Id；解包 {code,message,data}；code!==0 或网络失败抛出错误 */
async function api(path, opts = {}) {
  const headers = Object.assign({ 'X-User-Id': state.user }, opts.headers || {});
  let res;
  try {
    res = await fetch(path, Object.assign({}, opts, { headers }));
  } catch (e) {
    throw new Error('网络请求失败');
  }
  let json;
  try {
    json = await res.json();
  } catch (e) {
    throw new Error(`响应解析失败（HTTP ${res.status}）`);
  }
  if (json.code !== 0) {
    throw new Error(json.message || (`业务错误 code=${json.code}`));
  }
  return json.data;
}

/* ============================================================
 * 顶部：健康状态轮询
 * ============================================================ */
async function pollHealth() {
  try {
    const h = await api('/api/health');
    const up = h && h.status === 'UP';
    $('#healthDot').className = 'dot ' + (up ? 'up' : 'down');
    $('#healthText').textContent = up ? '系统正常' : '服务异常';
    $('#healthBox').title = h && h.services ? JSON.stringify(h.services) : '';
  } catch (e) {
    $('#healthDot').className = 'dot down';
    $('#healthText').textContent = '服务异常';
  }
}

/* ============================================================
 * 对话：会话列表
 * ============================================================ */
async function loadSessions() {
  try {
    // P1 项1：服务端不再接受 ?userId=，身份由 X-User-Id（api() 自动注入，deprecated 兼容）解析
    const data = await api(`/api/sessions`);
    state.sessions = data || [];
    renderSessions();
  } catch (e) {
    toast('会话列表加载失败：' + e.message);
  }
}

function renderSessions() {
  const ul = $('#sessionList');
  ul.innerHTML = '';
  if (!state.sessions.length) {
    ul.innerHTML = '<li class="empty-cell">暂无会话</li>';
    return;
  }
  state.sessions.forEach((s) => {
    const li = document.createElement('li');
    li.className = 'session-item' + (s.sessionId === state.currentSessionId ? ' active' : '');
    const title = esc(s.title || '未命名会话');
    li.innerHTML = `<span class="s-title" title="${title}">${title}</span>
      <button class="del-session" title="删除会话">×</button>`;
    li.querySelector('.s-title').addEventListener('click', () => selectSession(s.sessionId));
    li.querySelector('.del-session').addEventListener('click', (e) => {
      e.stopPropagation();
      deleteSession(s.sessionId);
    });
    ul.appendChild(li);
  });
}

/* 新建会话 */
async function newSession() {
  try {
    await api('/api/sessions', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ title: '新会话 ' + new Date().toLocaleTimeString() }),
    });
    await loadSessions();
  } catch (e) {
    toast('新建会话失败：' + e.message);
  }
}

/* 删除会话 */
async function deleteSession(id) {
  if (!confirm('确定删除该会话及其消息？')) return;
  try {
    await api(`/api/sessions/${id}`, { method: 'DELETE' });
    if (state.currentSessionId === id) {
      state.currentSessionId = null;
      $('#msgList').innerHTML = '<div class="empty-tip">选择左侧会话或直接发送问题开始对话</div>';
    }
    await loadSessions();
  } catch (e) {
    toast('删除会话失败：' + e.message);
  }
}

/* 选中会话 → 加载历史消息 */
async function selectSession(id) {
  state.currentSessionId = id;
  renderSessions();
  try {
    const msgs = await api(`/api/sessions/${id}/messages`);
    $('#msgList').innerHTML = '';
    (msgs || []).forEach((m) => addMsg(m.role === 'user' ? 'user' : 'assistant', m.content || ''));
    scrollBottom();
  } catch (e) {
    toast('消息加载失败：' + e.message);
  }
}

/* ============================================================
 * 对话：消息气泡渲染
 * ============================================================ */
function addMsg(role, content) {
  const wrap = document.createElement('div');
  wrap.className = 'msg ' + (role === 'user' ? 'right' : 'left');
  wrap.innerHTML =
    `<div class="bubble">${esc(content)}</div><div class="timeline"></div><div class="meta"></div>`;
  $('#msgList').appendChild(wrap);
  scrollBottom();
  return {
    el: wrap,
    body: wrap.querySelector('.bubble'),
    timeline: wrap.querySelector('.timeline'),
    meta: wrap.querySelector('.meta'),
  };
}

function scrollBottom() {
  const box = $('#msgList');
  box.scrollTop = box.scrollHeight;
}

/* ---------------- 发送消息（SSE 流式） ---------------- */
async function sendMessage(text) {
  text = (text || '').trim();
  if (!text || state.streaming) return;

  // 未选会话时自动创建一个（首句作为标题）
  let sid = state.currentSessionId;
  if (!sid) {
    try {
      const s = await api('/api/sessions', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ title: text.slice(0, 20) }),
      });
      sid = s.sessionId;
      state.currentSessionId = sid;
      await loadSessions();
    } catch (e) {
      toast('自动创建会话失败：' + e.message);
      return;
    }
  }

  addMsg('user', text);
  const a = addMsg('assistant', '');
  state.streaming = true;
  updateSendBtn();

  try {
    // 契约：GET /api/chat/stream?sessionId=&message=
    const url = `/api/chat/stream?sessionId=${encodeURIComponent(sid)}&message=${encodeURIComponent(text)}`;
    const res = await fetch(url, { headers: { 'X-User-Id': state.user } });
    if (!res.ok || !res.body) throw new Error('HTTP ' + res.status);
    await consumeSSE(res.body, {
      onStep: (ev) => renderStep(a.timeline, ev),
      onDelta: (t) => { a.body.textContent += t; scrollBottom(); },
      onDone: (info) => finalizeMsg(a, info),
    });
  } catch (e) {
    toast('流式请求失败：' + e.message);
    if (!a.body.textContent) a.body.textContent = '（请求失败，请重试）';
  } finally {
    state.streaming = false;
    updateSendBtn();
  }
}

function updateSendBtn() {
  const btn = $('#sendBtn');
  btn.disabled = state.streaming;
  btn.textContent = state.streaming ? '生成中…' : '发送';
}

/* ============================================================
 * SSE 解析器（健壮版）
 * 处理：TCP 分包/粘包、CRLF 与 LF 换行、event/data 分属多行、
 *       注释行(:开头)、多 data 行拼接、尾部残留帧
 * ============================================================ */
async function consumeSSE(stream, handlers) {
  const reader = stream.getReader();
  const decoder = new TextDecoder('utf-8');
  let buffer = '';       // 未消费完的字节（按文本累积）
  let curEvent = 'message';
  let curData = '';

  /* 拿到一个完整帧（空行触发）后分发 */
  function dispatch() {
    const data = curData;
    const eventName = curEvent; // 先捕获事件名，再重置
    curEvent = 'message';
    curData = '';
    if (data === '') return;
    if (data === '[DONE]') return; // 结束标记，无需解析
    let obj;
    try { obj = JSON.parse(data); } catch (e) { return; } // 容错：跳过坏帧
    if (handlers.onStep && eventName === 'step') handlers.onStep(obj);
    else if (handlers.onDelta && eventName === 'delta') handlers.onDelta(obj.text || '');
    else if (handlers.onDone && eventName === 'done') handlers.onDone(obj);
  }

  /* 逐行处理缓冲区 */
  function pump() {
    let idx;
    while ((idx = buffer.indexOf('\n')) >= 0) {
      let line = buffer.slice(0, idx);
      buffer = buffer.slice(idx + 1);
      if (line.endsWith('\r')) line = line.slice(0, -1); // 去掉 CRLF 的 \r
      if (line === '') { dispatch(); continue; }          // 空行 = 帧结束
      if (line[0] === ':') continue;                     // 注释/心跳行
      const colon = line.indexOf(':');
      const field = colon < 0 ? line : line.slice(0, colon);
      let val = colon < 0 ? '' : line.slice(colon + 1);
      if (val[0] === ' ') val = val.slice(1);             // SSE 规范：值前一个空格忽略
      if (field === 'event') curEvent = val;
      else if (field === 'data') curData = curData ? curData + '\n' + val : val;
      // id / retry 字段本页不关心，忽略
    }
  }

  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    pump();
  }
  decoder.decode(); // 刷新解码器
  if (buffer.trim() !== '') pump(); // 兜底处理尾部残留
}

/* ============================================================
 * 工具调用时间线卡片（step 事件渲染）
 * ============================================================ */
const STEP_LABEL = {
  QUERY_REWRITE: '查询改写', DECISION: '路由决策', TOOL_CALL: '工具调用',
  TOOL_RESULT: '工具结果', SUB_AGENT: '子代理', ANSWER: '回答模式',
};

function renderStep(timeline, ev) {
  const type = ev.type || 'UNKNOWN';
  const d = ev.detail || {};
  const card = document.createElement('div');
  card.className = 'step-card';

  let title = STEP_LABEL[type] || type;
  let summary = '';
  let bodyHtml = '';

  if (type === 'TOOL_CALL' || type === 'TOOL_RESULT') {
    title += ' · ' + (d.tool || '');
    summary = d.outputSummary || truncate(JSON.stringify(d.input || {}));
    bodyHtml = `<div>输入：<pre>${esc(JSON.stringify(d.input || {}, null, 2))}</pre></div>`
      + (d.outputSummary ? `<div>输出：<pre>${esc(d.outputSummary)}</pre></div>` : '');
  } else if (type === 'DECISION') {
    summary = `${d.intent || ''}：${d.reason || ''}`;
    bodyHtml = `<pre>${esc(JSON.stringify(d, null, 2))}</pre>`;
  } else if (type === 'SUB_AGENT') {
    summary = `${d.subAgent || ''}：${d.summary || ''}`;
    bodyHtml = `<pre>${esc(JSON.stringify(d, null, 2))}</pre>`;
  } else {
    summary = truncate(JSON.stringify(d));
    bodyHtml = `<pre>${esc(JSON.stringify(d, null, 2))}</pre>`;
  }

  card.innerHTML =
    `<div class="step-head">
       <span class="step-type t-${type.toLowerCase()}">${esc(title)}</span>
       <span class="step-sum">${esc(summary)}</span>
       <span class="step-toggle">▸</span>
     </div>
     <div class="step-body" hidden>${bodyHtml}</div>`;
  card.querySelector('.step-head').addEventListener('click', () => {
    const b = card.querySelector('.step-body');
    b.hidden = !b.hidden;
    card.querySelector('.step-toggle').textContent = b.hidden ? '▸' : '▾';
  });
  timeline.appendChild(card);
  scrollBottom();
}

/* done 事件：补充元信息（耗时/token/traceId） */
function finalizeMsg(a, info) {
  if (!info) return;
  const parts = [];
  if (info.latencyMs != null) parts.push(`耗时 ${info.latencyMs}ms`);
  if (info.tokens && info.tokens.total != null) parts.push(`tokens ${info.tokens.total}`);
  if (info.traceId) parts.push('trace ' + info.traceId);
  a.meta.textContent = parts.join(' · ');
}

/* ============================================================
 * 知识库页签
 * ============================================================ */
let pendingFile = null; // 待上传文件

async function loadDocs() {
  try {
    // P1 项1：服务端不再接受 ?userId=
    const list = await api(`/api/docs`);
    renderDocs(list || []);
  } catch (e) {
    toast('文档列表加载失败：' + e.message);
  }
}

function renderDocs(list) {
  const tb = $('#docsTbody');
  if (!list.length) {
    tb.innerHTML = '<tr><td colspan="7" class="empty-cell">暂无文档</td></tr>';
    return;
  }
  tb.innerHTML = '';
  list.forEach((d) => {
    const tr = document.createElement('tr');
    tr.innerHTML =
      `<td>${esc(d.title || d.filename)}</td>
       <td>${esc(d.filename)}</td>
       <td><span class="status-badge ${esc(d.status)}">${esc(d.status)}</span></td>
       <td>${d.chunkCount != null ? d.chunkCount : '-'}</td>
       <td>${esc(d.ownerId || '-')}</td>
       <td>${fmtTime(d.createdAt)}</td>
       <td><button class="btn danger small" data-id="${d.docId}">删除</button></td>`;
    tr.querySelector('.danger').addEventListener('click', () => deleteDoc(d.docId, d.title || d.filename));
    tb.appendChild(tr);
  });
}

async function deleteDoc(docId, name) {
  if (!confirm(`确定删除文档「${name}」？`)) return;
  try {
    await api(`/api/docs/${docId}`, { method: 'DELETE' });
    toast('文档已删除', 'ok');
    await loadDocs();
  } catch (e) {
    toast('删除失败：' + e.message);
  }
}

/* 上传：multipart，字段 file + 可选 title */
async function uploadDoc() {
  if (!pendingFile) { toast('请先选择文件'); return; }
  const btn = $('#uploadBtn');
  btn.disabled = true; btn.textContent = '上传中…';
  try {
    const fd = new FormData();
    fd.append('file', pendingFile);
    const title = $('#docTitle').value.trim();
    if (title) fd.append('title', title);
    // 注意：不要手动设置 Content-Type，浏览器自动带 boundary
    const data = await api('/api/docs/upload', { method: 'POST', body: fd });
    toast(`上传成功：${data.title || data.filename}，分片 ${data.chunkCount} 段`, 'ok');
    pendingFile = null;
    $('#fileInput').value = '';
    $('#docTitle').value = '';
    await loadDocs();
  } catch (e) {
    toast('上传失败：' + e.message);
  } finally {
    btn.disabled = false; btn.textContent = '上传';
  }
}

/* ============================================================
 * 审批页签
 * ============================================================ */
async function loadApprovals() {
  try {
    // P1 项1：审批申请人从认证上下文解析，不再带 ?userId=
    const list = await api(`/api/approvals/pending`);
    renderApprovals(list || []);
  } catch (e) {
    toast('审批列表加载失败：' + e.message);
  }
}

function renderApprovals(list) {
  const box = $('#approvalList');
  if (!list.length) {
    box.innerHTML = '<div class="empty-cell">暂无待审批事项</div>';
    return;
  }
  box.innerHTML = '';
  list.forEach((a) => {
    const card = document.createElement('div');
    card.className = 'approval-card';
    card.innerHTML =
      `<div class="appr-info">
         <div class="appr-action">动作：${esc(a.action)} ${a.target ? '→ ' + esc(a.target) : ''}</div>
         <div class="appr-params">参数：${esc(JSON.stringify(a.params || {}))}${a.reason ? '　原因：' + esc(a.reason) : ''}</div>
         <div class="appr-meta">请求人：${esc(a.requesterId || '-')}　时间：${fmtTime(a.createdAt)}</div>
       </div>
       <div class="appr-btns">
         <button class="btn ok small" data-op="approve">通过</button>
         <button class="btn danger small" data-op="reject">拒绝</button>
       </div>`;
    card.querySelector('[data-op=approve]').addEventListener('click', () => resolveApproval(a, true));
    card.querySelector('[data-op=reject]').addEventListener('click', () => resolveApproval(a, false));
    box.appendChild(card);
  });
}

async function resolveApproval(a, pass) {
  try {
    if (pass) {
      await api(`/api/approvals/${a.approvalId}/approve`, {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({}),
      });
      toast('已通过', 'ok');
    } else {
      const reason = prompt('请输入拒绝原因：', '');
      if (reason === null) return;
      await api(`/api/approvals/${a.approvalId}/reject`, {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ reason: reason || '无' }),
      });
      toast('已拒绝', 'ok');
    }
    await loadApprovals();
  } catch (e) {
    toast('操作失败：' + e.message);
  }
}

/* ============================================================
 * 评测页签
 * ============================================================ */
async function runEval() {
  const btn = $('#runEvalBtn');
  btn.disabled = true; btn.textContent = '评测中…';
  try {
    const data = await api('/api/eval/run', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ testSet: 'demo' }),
    });
    renderEval(data || {});
    toast('评测完成', 'ok');
  } catch (e) {
    toast('评测运行失败：' + e.message);
  } finally {
    btn.disabled = false; btn.textContent = '运行评测';
  }
}

function renderEval(data) {
  const m = data.metrics || {};
  const cards = [
    ['recall@k', m.recallAtK], ['precision@k', m.precisionAtK],
    ['MRR', m.mrr], ['幻觉率', m.hallucinationRate],
  ];
  $('#evalMetrics').innerHTML = cards.map(([label, v]) =>
    `<div class="metric-card"><div class="m-label">${label}</div>
     <div class="m-value">${v == null ? '-' : (typeof v === 'number' ? v.toFixed(4) : esc(v))}</div></div>`
  ).join('');

  const tb = $('#evalCasesTbody');
  const cases = data.cases || [];
  if (!cases.length) {
    tb.innerHTML = '<tr><td colspan="3" class="empty-cell">无用例</td></tr>';
    return;
  }
  tb.innerHTML = '';
  cases.forEach((c) => {
    const tr = document.createElement('tr');
    tr.innerHTML =
      `<td>${esc(c.question)}</td>
       <td><span class="${c.hit ? 'hit-yes' : 'hit-no'}">${c.hit ? '命中' : '未命中'}</span></td>
       <td>${esc(c.reason || '')}</td>`;
    tb.appendChild(tr);
  });
}

/* ============================================================
 * 页签切换 & 用户切换
 * ============================================================ */
function switchTab(name) {
  document.querySelectorAll('.tab').forEach((t) => {
    t.classList.toggle('active', t.dataset.tab === name);
  });
  document.querySelectorAll('.pane').forEach((p) => {
    p.classList.toggle('active', p.id === 'pane-' + name);
  });
  // 切换到对应页签时按需刷新数据
  if (name === 'docs') loadDocs();
  else if (name === 'approvals') loadApprovals();
}

/* 用户切换：重置并按新用户重新加载 */
function onUserChange() {
  state.user = $('#userSelect').value;
  state.currentSessionId = null;
  $('#msgList').innerHTML = '<div class="empty-tip">选择左侧会话或直接发送问题开始对话</div>';
  loadSessions();
  loadDocs();
  loadApprovals();
  pollHealth();
}

/* ============================================================
 * 事件绑定 & 初始化
 * ============================================================ */
function bindEvents() {
  // 页签
  document.querySelectorAll('.tab').forEach((t) =>
    t.addEventListener('click', () => switchTab(t.dataset.tab)));

  // 会话
  $('#newSessionBtn').addEventListener('click', newSession);

  // 发送
  $('#chatForm').addEventListener('submit', (e) => {
    e.preventDefault();
    const input = $('#chatInput');
    sendMessage(input.value);
    input.value = '';
  });

  // 用户切换
  $('#userSelect').addEventListener('change', onUserChange);

  // 知识库：拖拽 / 点选上传
  const dz = $('#dropZone');
  dz.addEventListener('click', () => $('#fileInput').click());
  $('#fileInput').addEventListener('change', (e) => {
    pendingFile = e.target.files[0] || null;
    if (pendingFile) dz.firstChild.textContent = `已选择：${pendingFile.name}　`;
  });
  ['dragover', 'dragleave', 'drop'].forEach((ev) =>
    dz.addEventListener(ev, (e) => {
      e.preventDefault();
      dz.classList.toggle('dragover', ev === 'dragover');
      if (ev === 'drop') {
        pendingFile = e.dataTransfer.files[0] || null;
        if (pendingFile) dz.firstChild.textContent = `已选择：${pendingFile.name}　`;
      }
    }));
  $('#uploadBtn').addEventListener('click', uploadDoc);
  $('#refreshDocsBtn').addEventListener('click', loadDocs);

  // 审批 / 评测
  $('#refreshApprBtn').addEventListener('click', loadApprovals);
  $('#runEvalBtn').addEventListener('click', runEval);
}

/* 启动 */
bindEvents();
loadSessions();
pollHealth();
setInterval(pollHealth, 10000); // 每 10s 刷新健康状态
