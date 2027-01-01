import { EventEmitter } from 'node:events';

/**
 * 进程内事件总线（docs/LEAP.md L3.1）：写入收件箱、待确认、设备指令时发出，
 * 实时通道（GET /api/v1/stream）据此立即通知手机来拉取，不再等 15 分钟轮询。
 *
 * 只发“有新东西”的信号，不带内容：内容仍走原有接口按权限读取。
 */
/** reminders：提醒被新建、修改或删除（手机据此立刻同步并重设本机闹钟） */
export type StoreEventType = 'outbox' | 'pending' | 'command' | 'reminders' | 'media' | 'insight';

export interface StoreEvent {
  type: StoreEventType;
  householdId: string;
  memberId: string;
}

class StoreEvents extends EventEmitter {
  publish(e: StoreEvent): void {
    this.emit(`${e.householdId}:${e.memberId}`, e);
  }

  /** 订阅某个成员的事件，返回取消函数。 */
  subscribe(householdId: string, memberId: string, fn: (e: StoreEvent) => void): () => void {
    const key = `${householdId}:${memberId}`;
    this.on(key, fn);
    return () => this.off(key, fn);
  }
}

export const storeEvents = new StoreEvents();
// 每台手机一个订阅；家庭规模下不会超过这个数
storeEvents.setMaxListeners(200);
