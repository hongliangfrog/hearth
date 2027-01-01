import { describe, expect, it } from 'vitest';
import {
  ReplayModel,
  RecordingModel,
  canonical,
  caseScriptEntries,
  parseRecordings,
  recordingLine,
  requestKey,
  scriptedKey,
} from '../src/recorder.js';
import type { Model, ModelRequest, RecordingEntry } from '../src/recorder.js';

/*
 * 回放与录制的测试（docs/R05_PLAN.md W5.1、W5.5）。
 *
 * 这一支是整个评测台"离线也能跑"的地基，所以重点全在**确定性**与**不撒谎**两件事上：
 * 同一份请求永远算出同一个键；没有回复时宁可失败，也不编一条让用例蒙过去。
 */

const req = (over: Partial<ModelRequest> = {}): ModelRequest => ({
  model: 'test-model',
  messages: [
    { role: 'system', content: '你是 Hearth 家庭管家。' },
    { role: 'user', content: '明早八点提醒我拿快递' },
  ],
  tools: [
    { name: 'reminder_create', description: '创建提醒', parameters: { type: 'object' } },
    { name: 'memory_save', description: '记一条', parameters: { type: 'object' } },
  ],
  ...over,
});

describe('规范化与请求键', () => {
  it('对象键排序后写入，顺序不同也是同一串', () => {
    expect(canonical({ b: 1, a: { d: 2, c: 3 } })).toBe(canonical({ a: { c: 3, d: 2 }, b: 1 }));
  });

  it('undefined 被丢掉，null 保留', () => {
    expect(canonical({ a: undefined, b: null })).toBe('{"b":null}');
  });

  it('工具清单的书写顺序不影响键', () => {
    const a = req();
    const b = req({ tools: [...a.tools].reverse() });
    expect(requestKey(a)).toBe(requestKey(b));
  });

  it('话改一个字，键就不同（录制不会串台）', () => {
    const a = req();
    const b = req({ messages: [{ role: 'system', content: '你是 Hearth 家庭管家。' }, { role: 'user', content: '明早九点提醒我拿快递' }] });
    expect(requestKey(a)).not.toBe(requestKey(b));
  });

  it('模型名进键：换模型不复用旧录制', () => {
    expect(requestKey(req())).not.toBe(requestKey(req({ model: 'other-model' })));
  });
});

describe('脚本化轨迹', () => {
  it('一步一条，键里带用例号与轮次', () => {
    const entries = caseScriptEntries('wb_x_001', [
      { call: 'reminder_create', args: { title: '拿快递' } },
      { reply: '排好了' },
    ]);
    expect(entries).toHaveLength(2);
    expect(entries[0]!.key).toBe(scriptedKey('wb_x_001', 0));
    expect(entries[0]!.reply.tool_calls).toEqual([{ id: 'c1', name: 'reminder_create', args: { title: '拿快递' } }]);
    expect(entries[1]!.reply.tool_calls).toBeUndefined();
    expect(entries[1]!.reply.text).toBe('排好了');
    expect(entries.every((e) => e.scripted === true)).toBe(true);
  });

  it('调用号写死时原样带上（幂等键可控）', () => {
    const [only] = caseScriptEntries('wb_x_001', [{ id: 'call_9', call: 'reminder_create' }]);
    expect(only?.reply.tool_calls?.[0]?.id).toBe('call_9');
  });
});

describe('回放模型', () => {
  const scripted: RecordingEntry[] = caseScriptEntries('wb_x_001', [
    { call: 'reminder_create', args: { title: '拿快递' } },
    { reply: '排好了' },
  ]);

  it('脚本条目按轮次顺序兜底', async () => {
    const m = new ReplayModel(scripted, 'wb_x_001');
    expect(m.scripted).toBe(true);
    expect((await m.complete(req())).tool_calls?.[0]?.name).toBe('reminder_create');
    expect((await m.complete(req())).text).toBe('排好了');
  });

  it('请求哈希命中的真实录制优先于脚本', async () => {
    const r = req();
    const real: RecordingEntry = {
      key: requestKey(r),
      case: 'wb_x_001',
      turn: 0,
      scripted: false,
      reply: { text: '真实模型的回复' },
    };
    const m = new ReplayModel([real, ...scripted], 'wb_x_001');
    expect(await m.complete(r)).toEqual({ text: '真实模型的回复' });
  });

  it('别的用例的条目一条都不取', async () => {
    const m = new ReplayModel(scripted, 'wb_other_001');
    await expect(m.complete(req())).rejects.toMatchObject({ code: 'no_recording' });
  });

  it('脚本用完就如实失败，绝不编一条回复', async () => {
    const m = new ReplayModel(scripted, 'wb_x_001');
    await m.complete(req());
    await m.complete(req());
    await expect(m.complete(req())).rejects.toMatchObject({ code: 'no_recording' });
  });

  it('录制模式关掉脚本兜底，否则永远问不到真实模型', async () => {
    const m = new ReplayModel(scripted, 'wb_x_001', { scriptedFallback: false });
    expect(m.tryComplete(req())).toBeUndefined();
    expect(m.scripted).toBe(false);
  });
});

describe('录制读写', () => {
  it('一行一条，写出来还能读回去', () => {
    const entry: RecordingEntry = {
      key: 'k1',
      case: 'wb_x_001',
      turn: 1,
      scripted: false,
      model: 'test-model',
      reply: { text: '好', tool_calls: [{ id: 'c1', name: 'reminder_create', args: {} }] },
    };
    const back = parseRecordings(recordingLine(entry));
    expect(back[0]).toMatchObject({ key: 'k1', case: 'wb_x_001', turn: 1, reply: entry.reply });
  });

  it('空行忽略，坏行报行号', () => {
    expect(parseRecordings('\n\n{"key":"k1","reply":{"text":"ok"}}\n')).toHaveLength(1);
    expect(() => parseRecordings('{"key":"k1","reply":{"text":"ok"}}\n{坏')).toThrow(/第 2 行/);
    expect(() => parseRecordings('{"key":"k1"}')).toThrow(/缺少 reply.text/);
    expect(() => parseRecordings('{"reply":{"text":"x"}}')).toThrow(/缺少 key/);
  });

  it('RecordingModel 把每一轮原样落进 sink，键取请求哈希', async () => {
    const delegate: Model = { complete: () => Promise.resolve({ text: '模型的回复' }) };
    const written: RecordingEntry[] = [];
    const m = new RecordingModel(delegate, (e) => written.push(e), 'wb_x_001');
    const r = req();
    await m.complete(r);
    await m.complete(r);
    expect(written.map((w) => w.turn)).toEqual([0, 1]);
    expect(written[0]!.key).toBe(requestKey(r));
    expect(written[0]!.scripted).toBe(false);
    expect(written[0]!.case).toBe('wb_x_001');
  });
});
