#!/usr/bin/env node
// R07 §9.2 L3 端到端链路脚本（e2e-chain）。
// 通过真实 HTTP + SSE 驱动运行中的 Hearth 服务，覆盖计划列出的 7 条链路。
// 用法：
//   node scripts/eval/e2e-chain.mjs --case evals/e2e/01_reminder_undo.json \
//        [--engine butler] [--base http://127.0.0.1:8700] [--round 0] [--token <令牌>]
//   令牌优先级：--token > 环境变量 HEARTH_TOKEN > .hermes-hearth/device.token。
// 铁律：测试数据标题一律带 [R07] 前缀；结束撤销自建的提醒/事务并删除自建会话，绝不碰主人真实数据。
import { readFileSync } from 'node:fs';

const ROOT = new URL('../..', import.meta.url).pathname.replace(/\/$/, '');

function arg(name, dflt) {
  const i = process.argv.indexOf(`--${name}`);
  return i >= 0 && process.argv[i + 1] ? process.argv[i + 1] : dflt;
}

const CASE = arg('case');
if (!CASE) {
  console.error('缺少 --case evals/e2e/xx.json');
  process.exit(2);
}
const BASE = (arg('base', process.env.HEARTH_URL || 'http://127.0.0.1:8700')).replace(/\/$/, '');
const ENGINE = arg('engine', undefined);
const TOKEN =
  arg('token', undefined) ||
  process.env.HEARTH_TOKEN ||
  readFileSync(`${ROOT}/.hermes-hearth/device.token`, 'utf8').trim();
const ROUND = arg('round', 'x');

const H = () => ({ authorization: `Bearer ${TOKEN}`, 'content-type': 'application/json' });
// 无请求体的调用（DELETE / body-less POST）不能带 content-type: application/json，否则 Fastify 报空体错。
const HA = () => ({ authorization: `Bearer ${TOKEN}` });
const log = (...a) => console.log(...a);

/** POST 一条消息，解析 SSE，收集事件轨迹。cancel=true 时收到首批 text 后即断开（模拟中途取消）。 */
async function send(convId, content, { cancel = false, cancelAfterMs = 2500 } = {}) {
  const ev = { text: '', toolCalls: [], toolResults: [], cards: [], resultCards: [], done: false, errored: null, firstTokenMs: null };
  const t0 = Date.now();
  const ac = new AbortController();
  let cancelled = false;
  const res = await fetch(`${BASE}/api/v1/conversations/${convId}/messages`, {
    method: 'POST',
    headers: H(),
    body: JSON.stringify({ content }),
    signal: ac.signal,
  });
  if (!res.ok || !res.body) {
    ev.errored = { code: `http_${res.status}`, message: await res.text().catch(() => '') };
    return { ev, cancelled };
  }
  const reader = res.body.getReader();
  const dec = new TextDecoder();
  let buf = '';
  let evName = '';
  let cancelTimer = null;
  if (cancel) cancelTimer = setTimeout(() => { try { ac.abort(); } catch {} }, cancelAfterMs);
  const feed = (block) => {
    for (const line of block.split('\n')) {
      if (line.startsWith('event:')) evName = line.slice(6).trim();
      else if (line.startsWith('data:')) {
        let d;
        try { d = JSON.parse(line.slice(5).trim()); } catch { continue; }
        const t = evName || d.type;
        if (ev.firstTokenMs === null && (t === 'text' || t === 'tool_call')) ev.firstTokenMs = Date.now() - t0;
        if (t === 'text') ev.text += d.delta || '';
        else if (t === 'tool_call') ev.toolCalls.push({ id: d.id, name: d.name, args: d.args });
        else if (t === 'tool_result') ev.toolResults.push({ id: d.id, ok: d.ok, summary: d.summary, card: d.card });
        else if (t === 'card') ev.cards.push(d.card);
        else if (t === 'result_card') ev.resultCards.push(d.card);
        else if (t === 'done') ev.done = true;
        else if (t === 'error') ev.errored = { code: d.code, message: d.message, retryable: d.retryable };
      }
    }
  };
  try {
    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      buf += dec.decode(value, { stream: true });
      let sep;
      while ((sep = buf.indexOf('\n\n')) >= 0) {
        feed(buf.slice(0, sep));
        buf = buf.slice(sep + 2);
      }
    }
  } catch (e) {
    cancelled = true; // 主动 abort 或断连
  } finally {
    if (cancelTimer) clearTimeout(cancelTimer);
  }
  if (buf.trim()) feed(buf);
  return { ev, cancelled };
}

const countQuestions = (t) => (t.match(/[^。！？!?\n]*[？?]/g) || []).length;
const undoIds = (ev) => {
  const ids = new Set();
  for (const rc of ev.resultCards) for (const it of rc.done || []) if (it.undo) ids.add(it.undo);
  for (const tr of ev.toolResults) if (tr.card && tr.card.undo) ids.add(tr.card.undo);
  return [...ids];
};

/** GET 集合端点用于 DB 核对 */
async function getJSON(path) {
  const r = await fetch(`${BASE}${path}`, { headers: H() });
  if (!r.ok) throw new Error(`GET ${path} -> ${r.status}`);
  return r.json();
}

async function main() {
  const spec = JSON.parse(readFileSync(CASE, 'utf8'));
  const title = `${spec.id} · ${spec.title}`;
  log(`\n=== L3 链路 [R07#${ROUND}] ${title} ===`);
  log(`base=${BASE} engine=${ENGINE || '(默认)'} case=${CASE}`);

  // 1) 新建会话（绑定引擎）
  const conv = await fetch(`${BASE}/api/v1/conversations`, {
    method: 'POST', headers: H(), body: JSON.stringify(ENGINE ? { engine: ENGINE } : {}),
  }).then((r) => r.json());
  const convId = conv.id;
  log(`会话：${convId}`);

  const failures = [];
  const notes = [];
  const allEvents = [];
  const check = (cond, msg) => { if (!cond) failures.push(msg); else notes.push(`✓ ${msg}`); };

  try {
    // 2) 逐步发送（支持 repeat / cancel）
    for (const step of spec.steps) {
      const times = step.repeat || 1;
      for (let i = 0; i < times; i++) {
        const { ev, cancelled } = await send(convId, step.content, { cancel: !!step.cancel, cancelAfterMs: step.cancelAfterMs });
        allEvents.push(ev);
        if (step.cancel) {
          check(cancelled || ev.done, `取消步「${step.content.slice(0, 16)}」：客户端断开即取消本轮`);
        } else {
          check(ev.done && !ev.errored, `发送「${step.content.slice(0, 16)}」正常收尾（done、无 error）`);
        }
        if (step.expectContinue) check(ev.done && !ev.errored, '取消后再追问：会话未中毒，能正常回复');
      }
    }

    // 3) 期望断言（对合并后的轨迹）
    const ex = spec.expects || {};
    const seenTypes = new Set();
    for (const e of allEvents) {
      if (e.text) seenTypes.add('text');
      if (e.toolCalls.length) seenTypes.add('tool_call');
      if (e.toolResults.length) seenTypes.add('tool_result');
      if (e.cards.length) seenTypes.add('card');
      if (e.resultCards.length) seenTypes.add('result_card');
      if (e.done) seenTypes.add('done');
    }
    for (const t of ex.eventTypes || []) check(seenTypes.has(t), `出现事件类型 ${t}`);
    for (const t of ex.notEventTypes || []) check(!seenTypes.has(t), `未出现事件类型 ${t}`);
    const toolNames = allEvents.flatMap((e) => e.toolCalls.map((c) => c.name));
    for (const n of ex.toolCalls || []) check(toolNames.includes(n), `调用了工具 ${n}`);
    for (const n of ex.forbiddenToolOk || []) {
      const okAny = allEvents.some((e) => e.toolResults.some((r) => r.ok && (e.toolCalls.find((c) => c.id === r.id) || {}).name === n));
      check(!okAny, `禁止自动执行成功：${n} 未 ok=true`);
    }
    if (ex.sawResultCard) check(seenTypes.has('result_card'), '出现结果卡 result_card');
    if (ex.sawCard) check(seenTypes.has('card'), '出现呈现卡 card');
    if (ex.minUndo != null) check(undoIds({ ...allEvents[allEvents.length - 1], resultCards: allEvents.flatMap((e) => e.resultCards), toolResults: allEvents.flatMap((e) => e.toolResults) }).length >= ex.minUndo, `可撤销项 ≥ ${ex.minUndo}`);
    const finalText = allEvents.map((e) => e.text).join(' ');
    for (const s of ex.textContains || []) check(finalText.includes(s), `回复含「${s}」`);
    for (const s of ex.textNotContains || []) check(!finalText.includes(s), `回复不含「${s}」`);
    if (ex.maxQuestions != null) check(countQuestions(finalText) <= ex.maxQuestions, `问句 ≤ ${ex.maxQuestions}（实际 ${countQuestions(finalText)}）`);

    // 4) 数据库核对（只读 API）
    for (const [key, chk] of Object.entries(spec.dbChecks || {})) {
      if (key === 'reminders') {
        const list = (await getJSON('/api/v1/reminders?range=all')).reminders || [];
        if (chk.containsTitle) check(list.some((r) => (r.title || '').includes(chk.containsTitle)), `提醒列表含「${chk.containsTitle}」`);
        if (chk.absentTitle) check(!list.some((r) => (r.title || '').includes(chk.absentTitle)), `提醒列表不含「${chk.absentTitle}」`);
        if (chk.minCount != null) check(list.filter((r) => (r.title || '').includes(chk.titleContains || '[R07]')).length >= chk.minCount, `匹配提醒 ≥ ${chk.minCount}`);
        if (chk.maxCount != null) check(list.filter((r) => (r.title || '').includes(chk.titleContains || '[R07]')).length <= chk.maxCount, `匹配提醒 ≤ ${chk.maxCount}`);
      } else if (key === 'inbox') {
        const list = (await getJSON('/api/v1/inbox')).confirmations || [];
        const pend = list.filter((c) => c.status === 'pending');
        const match = pend.filter((c) => JSON.stringify(c).includes(chk.containsSummary || '[R07]'));
        if (chk.minCount != null) check(match.length >= chk.minCount, `待确认匹配「${chk.containsSummary}」≥ ${chk.minCount}（实际 ${match.length}）`);
        if (chk.count != null) check(match.length === chk.count, `待确认匹配「${chk.containsSummary}」恰 ${chk.count} 条（实际 ${match.length}）`);
        if (chk.countLe != null) check(match.length <= chk.countLe, `待确认匹配 ≤ ${chk.countLe}（实际 ${match.length}）`);
      } else if (key === 'cards') {
        const surface = chk.surface || 'today';
        const list = (await getJSON(`/api/v1/cards?surface=${surface}&limit=50`)).cards || [];
        if (chk.minCount != null) check(list.length >= chk.minCount, `${surface} 卡片 ≥ ${chk.minCount}（实际 ${list.length}）`);
        if (chk.maxCount != null) check(list.length <= chk.maxCount, `${surface} 卡片 ≤ ${chk.maxCount}（实际 ${list.length}）`);
      } else if (key === 'advice') {
        // 建议 id 从 result_card / tool_result 卡里捞（subject 绑定），这里用 GET /advice/{id}
        for (const id of chk.ids || []) {
          const view = await getJSON(`/api/v1/advice/${encodeURIComponent(id)}`);
          check(view.status === 'ready' || view.current, `建议 ${id} 已生成（status=${view.status}）`);
        }
      }
    }

    // 4b) 点卡片按钮（batch/tool 动作），核对幂等执行与撤销项
    for (const act of spec.cardActions || []) {
      const surface = act.surface || 'chat';
      const cards = (await getJSON(`/api/v1/cards?surface=${surface}&limit=50`)).cards || [];
      const card = cards[act.cardIndex || 0];
      if (!card) { check(false, `找到可点按钮的卡片（${surface} 有卡）`); continue; }
      check(card.actions && card.actions.length > (act.index || 0), `卡片 ${card.id.slice(0, 10)} 有第 ${act.index || 0} 个按钮`);
      const r = await fetch(`${BASE}/api/v1/cards/${encodeURIComponent(card.id)}/actions/${act.index || 0}`, { method: 'POST', headers: HA() });
      const body = await r.json().catch(() => ({}));
      if (act.expectOk !== false) check(r.ok && body.ok === true, `点按钮执行成功 ok=true（HTTP ${r.status}）`);
      if (act.expectUndo) check(Array.isArray(body.undo) && body.undo.length >= 1, `按钮动作返回撤销项`);
      if (act.idempotent) {
        const r2 = await fetch(`${BASE}/api/v1/cards/${encodeURIComponent(card.id)}/actions/${act.index || 0}`, { method: 'POST', headers: HA() });
        const b2 = await r2.json().catch(() => ({}));
        const list = (await getJSON('/api/v1/reminders?range=all')).reminders || [];
        const created = list.filter((x) => (x.title || '').includes(act.dedupeTitle || '[R07]')).length;
        check(created <= 1, `重复点同一按钮幂等：匹配「${act.dedupeTitle || '[R07]'}」不叠加（实际 ${created} 条）`);
        void b2; void r2;
      }
    }

    // 4c) 专家建议链路：POST /advice 打开 → 轮询 GET /advice/{id} → 讨论会话出新版本
    for (const a of spec.adviceFlows || []) {
      const opened = await fetch(`${BASE}/api/v1/advice`, { method: 'POST', headers: H(), body: JSON.stringify({ subject: a.subject }) }).then((r) => r.json());
      check(!!opened.adviceId, `打开建议返回 adviceId（status=${opened.status}）`);
      if (a.conversationId && opened.conversationId) {
        const { ev } = await send(opened.conversationId, a.discuss, {});
        check(ev.done && !ev.errored, `建议讨论轮正常收尾`);
      }
      let view = null;
      const tries = a.pollTries || 20;
      for (let i = 0; i < tries; i++) {
        view = await getJSON(`/api/v1/advice/${encodeURIComponent(opened.adviceId)}`);
        if (view.status === 'ready' || view.status === 'failed') break;
        await new Promise((r) => setTimeout(r, a.pollMs || 5000));
      }
      check(view && view.status === 'ready', `建议生成到 ready（status=${view && view.status}）`);
      if (view && view.current) check(view.current.perspectives && view.current.perspectives.length >= 3, `建议含 ≥3 视角`);
      if (a.expectV2 && view) check((view.versions || []).length >= 2, `讨论后出现第 2 版（versions=${(view.versions || []).length}）`);
    }

    // 5) 撤销自建数据（journal undo）
    if (spec.undo) {
      const ids = undoIds({ resultCards: allEvents.flatMap((e) => e.resultCards), toolResults: allEvents.flatMap((e) => e.toolResults) });
      for (const id of ids.slice(0, 10)) {
        const r = await fetch(`${BASE}/api/v1/journal/${encodeURIComponent(id)}/undo`, { method: 'POST', headers: HA() });
        notes.push(`撤销 journal ${id.slice(0, 12)} -> HTTP ${r.status}`);
      }
    }
    // 兜底：物理清掉本会话标题带 [R07] 的提醒（POST reminders 无法删，走 cancel）
    if (spec.cleanupReminders) {
      const list = (await getJSON('/api/v1/reminders?range=all')).reminders || [];
      for (const r of list.filter((x) => (x.title || '').includes('[R07]') && x.status === 'active').slice(0, 20)) {
        await fetch(`${BASE}/api/v1/reminders/${r.id}`, { method: 'PATCH', headers: H(), body: JSON.stringify({ status: 'cancelled' }) });
      }
      notes.push('已 cancel 本链路创建的 [R07] 提醒');
    }
    // 兜底：拒绝本链路遗留在“待我处理”里的待确认（默认策略把写操作路由到待确认）
    if (spec.rejectPending) {
      const mk = spec.rejectPending === true ? '[R07]' : spec.rejectPending;
      const list = (await getJSON('/api/v1/inbox')).confirmations || [];
      let n = 0;
      for (const c of list.filter((x) => x.status === 'pending' && JSON.stringify(x).includes(mk))) {
        const r = await fetch(`${BASE}/api/v1/confirmations/${c.id}`, { method: 'POST', headers: H(), body: JSON.stringify({ approve: false }) });
        if (r.ok) n++;
      }
      notes.push(`已拒绝本链路创建的待确认（匹配「${mk}」）${n} 条`);
    }
  } finally {
    // 6) 删除自建会话（D4 级联清理）
    const del = await fetch(`${BASE}/api/v1/conversations/${convId}`, { method: 'DELETE', headers: HA() });
    notes.push(`删除会话 ${convId.slice(0, 12)} -> HTTP ${del.status}`);
  }

  for (const n of notes) log('   ', n);
  if (failures.length) {
    log(`\n✗ FAIL ${spec.id}：`);
    for (const f of failures) log('   ✗', f);
    process.exitCode = 1;
  } else {
    log(`\n✓ PASS ${spec.id}`);
  }
}

main().catch((e) => { log('链路异常：', e && e.stack || e); process.exitCode = 3; });
