#!/usr/bin/env node
/* global process, setTimeout */
// 模拟 DeepSeek Harness SDK runtime（dsh --profile sdk）的 stdio JSON-RPC 行为，用于适配器测试。
// 协议：dsh-sdk-protocol —— initialize / session/prompt / shutdown；通知 session.event / session.status。
// 行为由提示词决定：
//   含 "tool"  → 先调用 mcp__hearth__matter_create，再回复
//   含 "fail"  → turn/end reason=error
//   含 "hang"  → 永不结束（测试超时与取消）
//   含 "crash" → 回半句就退出进程（测试子进程崩溃）
//   其他       → 回复 "收到：<最后一行>"
// 环境变量：
//   FAKE_DSH_FAIL_INIT=1      → initialize 报错（测试握手失败）
//   FAKE_DSH_REQUIRE_HISTORY=1 → 提示词里没有 <earlier-conversation> 时回 "session not found"
//                                （测试会话续接：映射失效后必须带历史重建会话）
//   FAKE_DSH_ALREADY_EXISTS="cnv_a,cnv_b"
//                              → 对列入的 sessionId 回 "session … already exists"（不论提示词）
//                                （测试 D1：取消重启后旧 key 在磁盘上已存在，create 被拒；
//                                 只有换一个不在列的新 key 才能建成——如实建模按 key 的持久化）
import { createInterface } from 'node:readline';

const send = (obj) => process.stdout.write(`${JSON.stringify({ jsonrpc: '2.0', ...obj })}\n`);
const notify = (method, params) => send({ method, params });
let seq = 0;
let initialized = false;
const ev = (sessionId, type, data) =>
  notify('session.event', { sessionId, event: { type, seq: ++seq, time: Date.now(), data } });

const rl = createInterface({ input: process.stdin });
rl.on('line', (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.method === 'initialize') {
    if (process.env.FAKE_DSH_FAIL_INIT) {
      send({ id: msg.id, error: { code: -32602, message: 'unknown provider route' } });
      return;
    }
    initialized = true;
    send({
      id: msg.id,
      result: { serverInfo: { name: 'deepseek-harness-sdk-runtime', version: '0.0.1' } },
    });
    return;
  }
  if (msg.method === 'shutdown') {
    send({ id: msg.id, result: {} });
    setTimeout(() => process.exit(0), 10);
    return;
  }
  if (msg.method === 'session/prompt') {
    if (!initialized) {
      send({ id: msg.id, error: { code: -32002, message: 'not initialized' } });
      return;
    }
    const { sessionId, contentBlocks } = msg.params;
    const text = contentBlocks.map((b) => b.text ?? '').join('');
    if (process.env.FAKE_DSH_REQUIRE_HISTORY && !text.includes('earlier-conversation')) {
      send({ id: msg.id, error: { code: -32001, message: `session not found: ${sessionId}` } });
      return;
    }
    if (process.env.FAKE_DSH_ALREADY_EXISTS) {
      const poisoned = process.env.FAKE_DSH_ALREADY_EXISTS.split(',').map((s) => s.trim());
      if (poisoned.includes(sessionId)) {
        send({ id: msg.id, error: { code: -32009, message: `session "${sessionId}" already exists` } });
        return;
      }
    }
    send({ id: msg.id, result: { messageId: `m${seq}` } });
    // 入队前的 idle 状态（适配器必须忽略它）
    notify('session.status', { sessionId, status: 'idle' });
    setTimeout(() => {
      notify('session.status', { sessionId, status: 'running' });
      ev(sessionId, 'turn/start', { turn: 1 });
      ev(sessionId, 'user/message', { turn: 1, message: { role: 'user', content: contentBlocks } });
      if (text.includes('hang')) return;
      if (text.includes('crash')) {
        // 只说半句就死：适配器必须靠连接关闭立刻结束，不能干等到超时
        ev(sessionId, 'assistant/message', {
          turn: 1,
          step: 1,
          message: { role: 'assistant', content: [{ type: 'text', text: '收到一半' }] },
          stream: [],
        });
        setTimeout(() => process.exit(7), 5);
        return;
      }
      if (text.includes('fail')) {
        ev(sessionId, 'turn/end', {
          turn: 1,
          reason: { kind: 'error', error: { message: 'Insufficient Balance', code: 'HTTP_402' } },
        });
        notify('session.status', { sessionId, status: 'idle' });
        return;
      }
      if (text.includes('tool')) {
        ev(sessionId, 'tool/call', {
          turn: 1,
          step: 1,
          callId: 'call_1',
          name: 'mcp__hearth__matter_create',
          arguments: '{"title":"交研学费"}',
        });
        ev(sessionId, 'tool/result', {
          turn: 1,
          step: 1,
          message: { role: 'tool', toolCallId: 'call_1', content: [{ type: 'text', text: 'ok' }] },
        });
        ev(sessionId, 'assistant/message', {
          turn: 1,
          step: 1,
          message: {
            role: 'assistant',
            content: [
              { type: 'reasoning', text: '思考' },
              { type: 'text', text: '已交给管家跟进' },
            ],
          },
          stream: [],
          usage: { inputTokens: 100, outputTokens: 10 },
        });
      } else {
        const last = text.split('\n').pop();
        ev(sessionId, 'assistant/message', {
          turn: 1,
          step: 1,
          message: { role: 'assistant', content: [{ type: 'text', text: `收到：${last}` }] },
          stream: [],
          usage: { inputTokens: 50, outputTokens: 5 },
        });
      }
      ev(sessionId, 'turn/end', { turn: 1, reason: { kind: 'completed' } });
      notify('session.status', { sessionId, status: 'idle' });
    }, 5);
  }
});
rl.on('close', () => process.exit(0));
