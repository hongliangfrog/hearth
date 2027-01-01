/**
 * D4 会话删除的数据层行为：级联清理消息、引擎会话映射与会话绑定的后台任务；
 * 只能删本人的；排队/进行中的任务被识别（供路由挡 409）。
 */
import { describe, expect, it } from 'vitest';
import { createStore, openDatabase } from '@hearth/store';
import type { Scope, Store } from '@hearth/store';

const SECRET = 'test-secret-test-secret-test-secret-00';

function freshStore(): { store: Store; scope: Scope; other: Scope } {
  const store = createStore(openDatabase(':memory:'), SECRET);
  const { household, owner } = store.households.ensure({
    name: 'h',
    timezone: 'Asia/Shanghai',
    ownerName: 'o',
  });
  const second = store.members.add(household.id, { name: '家人', role: 'adult' });
  return {
    store,
    scope: { householdId: household.id, memberId: owner.id },
    other: { householdId: household.id, memberId: second.id },
  };
}

describe('ConversationRepo.delete（D4）', () => {
  it('删除会话时级联清理消息与引擎会话映射', () => {
    const { store, scope } = freshStore();
    const conv = store.conversations.create(scope, 'dsh', '测试会话');
    store.conversations.appendMessage(conv.id, 'user', '你好');
    store.conversations.appendMessage(conv.id, 'assistant', '在的');
    store.engineSessions.set(conv.id, 'dsh', 'sess-abc');

    expect(store.conversations.delete(scope, conv.id)).toBe(true);

    expect(store.conversations.get(scope, conv.id)).toBeUndefined();
    expect(store.conversations.recentMessages(conv.id, 200, false)).toHaveLength(0);
    expect(store.engineSessions.get(conv.id, 'dsh')).toBeUndefined();
  });

  it('删不存在的会话返回 false', () => {
    const { store, scope } = freshStore();
    expect(store.conversations.delete(scope, 'cnv_nope')).toBe(false);
  });

  it('只能删本人的：别人的会话删不掉', () => {
    const { store, scope, other } = freshStore();
    const conv = store.conversations.create(scope, 'dsh', '我的会话');
    expect(store.conversations.delete(other, conv.id)).toBe(false);
    // 原会话仍在
    expect(store.conversations.get(scope, conv.id)).toBeDefined();
  });

  it('会话绑定的后台任务随会话一并删除（butler_task 无外键级联，靠事务先删）', () => {
    const { store, scope } = freshStore();
    const conv = store.conversations.create(scope, 'dsh', '带任务的会话');
    const task = store.tasks.create(scope, {
      engineId: 'dsh',
      conversationId: conv.id,
      title: '后台整理',
      prompt: '整理一下',
    });
    expect(store.tasks.hasActiveForConversation(conv.id)).toBe(true); // queued

    expect(store.conversations.delete(scope, conv.id)).toBe(true);
    expect(store.tasks.get(scope, task.id)).toBeUndefined();
    expect(store.tasks.hasActiveForConversation(conv.id)).toBe(false);
  });

  it('已完成（done）的任务不算进行中，不挡删除', () => {
    const { store, scope } = freshStore();
    const conv = store.conversations.create(scope, 'dsh', '跑完的任务');
    const task = store.tasks.create(scope, {
      engineId: 'dsh',
      conversationId: conv.id,
      title: '已完成',
      prompt: 'x',
    });
    store.tasks.claim(task.id);
    store.tasks.finish(task.id, { status: 'done', toolCalls: 1 });
    expect(store.tasks.hasActiveForConversation(conv.id)).toBe(false);
    expect(store.conversations.delete(scope, conv.id)).toBe(true);
  });
});
