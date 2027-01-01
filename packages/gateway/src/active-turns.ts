import { randomUUID } from 'node:crypto';
import type { Origin } from '@hearth/core';

/**
 * 正在进行的对话轮次登记（需求 11.2、13.1、27.2）。
 *
 * 外部引擎（DeepSeek Harness / Hermes）通过 MCP 回调 Hearth 工具时，请求里只有引擎令牌，
 * 不知道这次调用属于哪个会话、是谁发起的。ConversationService 在每轮开始 / 结束时登记在这里，
 * MCP 路由据此补全：会话 ID（决策门禁）、来源（外部内容触发的要降权）、轮次 ID（幂等键）。
 */
export interface ActiveTurn {
  turnId: string;
  conversationId: string;
  memberId: string;
  householdId: string;
  engineId: string;
  origin: Origin;
  startedAt: number;
}

/** 来源可信度：数字越大越不可信。 */
const DISTRUST: Record<Origin, number> = { user: 0, schedule: 1, event: 2, untrusted_content: 3 };

export class ActiveTurns {
  private readonly turns = new Map<string, ActiveTurn>();

  begin(input: Omit<ActiveTurn, 'turnId' | 'startedAt'>): ActiveTurn {
    const t: ActiveTurn = { ...input, turnId: randomUUID(), startedAt: Date.now() };
    this.turns.set(t.turnId, t);
    return t;
  }

  end(turnId: string): void {
    this.turns.delete(turnId);
  }

  /**
   * 找到这位成员通过某引擎发起的、正在进行的轮次。
   * 只有一个时直接用；同时有多个（例如聊天和后台任务并行）无法区分时，
   * 来源取最不可信的那个（宁可多问主人一次），会话取其中最近开始的。
   */
  resolve(householdId: string, memberId: string, engineId: string | null): ActiveTurn | undefined {
    const mine = [...this.turns.values()].filter(
      (t) => t.householdId === householdId && t.memberId === memberId && (engineId === null || t.engineId === engineId),
    );
    if (mine.length === 0) return undefined;
    if (mine.length === 1) return mine[0];
    const latest = mine.reduce((a, b) => (b.startedAt > a.startedAt ? b : a));
    const worst = mine.reduce((a, b) => (DISTRUST[b.origin] > DISTRUST[a.origin] ? b : a));
    return { ...latest, origin: worst.origin };
  }

  get size(): number {
    return this.turns.size;
  }

  /** 该会话是否有正在进行的轮次（删除会话前用来挡并发）。 */
  isBusy(conversationId: string): boolean {
    for (const t of this.turns.values()) if (t.conversationId === conversationId) return true;
    return false;
  }
}
