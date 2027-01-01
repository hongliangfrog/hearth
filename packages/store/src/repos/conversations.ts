import { newId, nowIso } from '@hearth/core';
import type { Db } from '../db.js';
import type { Scope } from './memories.js';

export interface Conversation {
  id: string;
  memberId: string;
  engineId: string;
  title: string | null;
  createdAt: string;
  updatedAt: string;
}

export type MessageRole = 'user' | 'assistant';
export type MessageStatus = 'complete' | 'error' | 'cancelled';

export interface Message {
  id: string;
  conversationId: string;
  role: MessageRole;
  content: string;
  status: MessageStatus;
  createdAt: string;
}

interface ConversationRow {
  id: string;
  member_id: string;
  engine_id: string;
  title: string | null;
  created_at: string;
  updated_at: string;
}

interface MessageRow {
  id: string;
  conversation_id: string;
  role: MessageRole;
  content: string;
  status: MessageStatus;
  created_at: string;
}

const toConversation = (r: ConversationRow): Conversation => ({
  id: r.id,
  memberId: r.member_id,
  engineId: r.engine_id,
  title: r.title,
  createdAt: r.created_at,
  updatedAt: r.updated_at,
});

const toMessage = (r: MessageRow): Message => ({
  id: r.id,
  conversationId: r.conversation_id,
  role: r.role,
  content: r.content,
  status: r.status,
  createdAt: r.created_at,
});

/**
 * 对话记录。会话创建时绑定引擎，之后不再改变（切换默认引擎只影响新会话）。
 * Hearth 保存完整对话，因此即使更换引擎，历史记录仍然可查。
 */
export class ConversationRepo {
  constructor(private readonly db: Db) {}

  create(scope: Scope, engineId: string, title?: string): Conversation {
    const now = nowIso();
    const row: ConversationRow = {
      id: newId('cnv'),
      member_id: scope.memberId,
      engine_id: engineId,
      title: title ?? null,
      created_at: now,
      updated_at: now,
    };
    this.db
      .prepare(
        'INSERT INTO conversation (id, household_id, member_id, engine_id, title, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)',
      )
      .run(
        row.id,
        scope.householdId,
        row.member_id,
        row.engine_id,
        row.title,
        row.created_at,
        row.updated_at,
      );
    return toConversation(row);
  }

  get(scope: Scope, id: string): Conversation | undefined {
    const row = this.db
      .prepare<
        [string, string, string],
        ConversationRow
      >('SELECT id, member_id, engine_id, title, created_at, updated_at FROM conversation WHERE id = ? AND household_id = ? AND member_id = ?')
      .get(id, scope.householdId, scope.memberId);
    return row ? toConversation(row) : undefined;
  }

  list(scope: Scope, limit = 50): Conversation[] {
    return this.db
      .prepare<
        [string, string, number],
        ConversationRow
      >('SELECT id, member_id, engine_id, title, created_at, updated_at FROM conversation WHERE household_id = ? AND member_id = ? ORDER BY updated_at DESC LIMIT ?')
      .all(scope.householdId, scope.memberId, limit)
      .map(toConversation);
  }

  /**
   * 删除会话（D4）：只能删本人的。消息与引擎会话映射靠外键 ON DELETE CASCADE 自动清理；
   * 会话绑定的后台任务记录（butler_task 对会话无级联）需在同一事务里先删，否则会话删不掉。
   * 进行中轮次由路由挡在门外（409）；不存在或不属于该成员时返回 false。
   */
  delete(scope: Scope, id: string): boolean {
    if (!this.get(scope, id)) return false;
    this.db.transaction(() => {
      this.db.prepare('DELETE FROM butler_task WHERE conversation_id = ?').run(id);
      this.db.prepare('DELETE FROM conversation WHERE id = ?').run(id);
    })();
    return true;
  }

  appendMessage(
    conversationId: string,
    role: MessageRole,
    content: string,
    status: MessageStatus = 'complete',
  ): Message {
    const row: MessageRow = {
      id: newId('msg'),
      conversation_id: conversationId,
      role,
      content,
      status,
      created_at: nowIso(),
    };
    this.db.transaction(() => {
      this.db
        .prepare(
          'INSERT INTO message (id, conversation_id, role, content, status, created_at) VALUES (?, ?, ?, ?, ?, ?)',
        )
        .run(row.id, row.conversation_id, row.role, row.content, row.status, row.created_at);
      // 首条用户消息作为标题
      this.db
        .prepare('UPDATE conversation SET updated_at = ?, title = COALESCE(title, ?) WHERE id = ?')
        .run(row.created_at, role === 'user' ? content.slice(0, 40) : null, conversationId);
    })();
    return toMessage(row);
  }

  /** 在自己的对话里搜索（标题或消息内容），每个会话返回最新一条命中的片段。 */
  search(
    scope: Scope,
    query: string,
    limit = 30,
  ): Array<{ conversation: Conversation; snippet: string; at: string }> {
    const q = `%${query.trim().replace(/[\\%_]/g, (c) => `\\${c}`)}%`;
    const rows = this.db
      .prepare<
        [{ h: string; m: string; q: string; limit: number }],
        {
          id: string;
          member_id: string;
          engine_id: string;
          title: string | null;
          created_at: string;
          updated_at: string;
          content: string | null;
          at: string | null;
        }
      >(
        `SELECT c.id, c.member_id, c.engine_id, c.title, c.created_at, c.updated_at,
                (SELECT m.content FROM message m WHERE m.conversation_id = c.id AND m.content LIKE @q ESCAPE '\\' ORDER BY m.created_at DESC LIMIT 1) AS content,
                (SELECT m.created_at FROM message m WHERE m.conversation_id = c.id AND m.content LIKE @q ESCAPE '\\' ORDER BY m.created_at DESC LIMIT 1) AS at
         FROM conversation c
         WHERE c.household_id = @h AND c.member_id = @m
           AND (c.title LIKE @q ESCAPE '\\' OR EXISTS (SELECT 1 FROM message m WHERE m.conversation_id = c.id AND m.content LIKE @q ESCAPE '\\'))
         ORDER BY c.updated_at DESC LIMIT @limit`,
      )
      .all({ h: scope.householdId, m: scope.memberId, q, limit });
    const needle = query.trim();
    return rows.map((r) => {
      const text = r.content ?? r.title ?? '';
      const i = text.indexOf(needle);
      const snippet =
        i < 0
          ? text.slice(0, 80)
          : `${i > 20 ? '…' : ''}${text.slice(Math.max(0, i - 20), i + 60)}`;
      return {
        conversation: toConversation({
          id: r.id,
          member_id: r.member_id,
          engine_id: r.engine_id,
          title: r.title,
          created_at: r.created_at,
          updated_at: r.updated_at,
        }),
        snippet,
        at: r.at ?? r.updated_at,
      };
    });
  }

  /** 改标题（模型生成的短标题，或主人手动改）。 */
  rename(scope: Scope, conversationId: string, title: string): boolean {
    return (
      this.db
        .prepare(
          'UPDATE conversation SET title = ? WHERE id = ? AND household_id = ? AND member_id = ?',
        )
        .run(title.trim().slice(0, 40), conversationId, scope.householdId, scope.memberId).changes >
      0
    );
  }

  /** 会话里的消息条数（用于判断是否首轮）。 */
  messageCount(conversationId: string): number {
    return (
      this.db
        .prepare<
          [string],
          { n: number }
        >('SELECT COUNT(*) AS n FROM message WHERE conversation_id = ?')
        .get(conversationId)?.n ?? 0
    );
  }

  /** 最近的消息（按时间正序），默认只取完整的消息用于构建上下文。 */
  recentMessages(conversationId: string, limit: number, onlyComplete = true): Message[] {
    const rows = this.db
      .prepare<[string, number], MessageRow>(
        `SELECT id, conversation_id, role, content, status, created_at FROM message
         WHERE conversation_id = ? ${onlyComplete ? "AND status = 'complete'" : ''}
         ORDER BY created_at DESC LIMIT ?`,
      )
      .all(conversationId, limit);
    return rows.reverse().map(toMessage);
  }
}
