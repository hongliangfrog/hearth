import type { Logger } from '@hearth/core';
import { errorMessage, sanitizeText } from '@hearth/core';

export interface Notification {
  title: string;
  body: string;
  /** 1（最低）~ 5（最高），对应 ntfy priority */
  priority?: 1 | 2 | 3 | 4 | 5;
  tags?: string[];
  /** 关联对象（手机据此决定点按打开哪里、通知按钮操作哪个对象） */
  ref?: { nudgeId?: string; reminderId?: string; matterId?: string; taskId?: string };
}

export interface Notifier {
  send(memberId: string, n: Notification): Promise<boolean>;
}

export interface NtfyOptions {
  baseUrl: string;
  topic: string;
  token?: string;
  includeContent: boolean;
  logger: Logger;
}

/**
 * ntfy 推送（自托管）。P0 所有成员共用一个主题；P2 多成员后按成员分主题。
 * includeContent=false 时只推送“你有新提醒”，内容在 App 内查看，避免内容出现在锁屏和通知通道中。
 */
export class NtfyNotifier implements Notifier {
  constructor(private readonly options: NtfyOptions) {}

  async send(_memberId: string, n: Notification): Promise<boolean> {
    const { baseUrl, topic, token, includeContent, logger } = this.options;
    const headers: Record<string, string> = {
      Title: encodeHeader(includeContent ? n.title : 'Hearth'),
      Priority: String(n.priority ?? 3),
    };
    if (n.tags?.length) headers['Tags'] = n.tags.join(',');
    if (token) headers['Authorization'] = `Bearer ${token}`;
    try {
      const res = await fetch(`${baseUrl.replace(/\/+$/, '')}/${encodeURIComponent(topic)}`, {
        method: 'POST',
        headers,
        body: includeContent ? n.body : '你有一条新提醒，请打开 Hearth 查看',
        signal: AbortSignal.timeout(10_000),
      });
      await res.body?.cancel();
      if (!res.ok) {
        logger.warn({ status: res.status }, 'ntfy 推送失败');
        return false;
      }
      return true;
    } catch (err) {
      logger.warn({ err: errorMessage(err) }, 'ntfy 推送失败');
      return false;
    }
  }
}

/** 未配置推送时使用：只写日志，不外发。 */
export class LogNotifier implements Notifier {
  constructor(private readonly logger: Logger) {}

  send(memberId: string, n: Notification): Promise<boolean> {
    this.logger.info({ memberId, title: n.title }, '提醒到期（未配置推送通道）');
    return Promise.resolve(true);
  }
}

/** HTTP 头只能是 Latin-1，中文标题按 RFC 2047 编码（ntfy 支持）。 */
function encodeHeader(value: string): string {
  // eslint-disable-next-line no-control-regex
  if (/^[\x00-\x7F]*$/.test(value)) return value;
  return `=?UTF-8?B?${Buffer.from(value, 'utf8').toString('base64')}?=`;
}

/** 手机收件箱的写入接口（由 @hearth/store 的 OutboxRepo 实现；这里只依赖窄接口）。 */
export interface OutboxSink {
  push(
    scope: { householdId: string; memberId: string },
    item: { title: string; body: string; priority?: number; ref?: Notification['ref'] },
  ): string;
}

/**
 * 手机收件箱推送：写入服务端收件箱，手机后台拉取后在本机弹通知。
 * 不经过任何第三方推送服务；家里主机可达时延迟取决于手机的拉取间隔（前台实时，后台约 15 分钟）。
 */
export class OutboxNotifier implements Notifier {
  constructor(
    private readonly outbox: OutboxSink,
    private readonly householdId: string,
  ) {}

  send(memberId: string, n: Notification): Promise<boolean> {
    this.outbox.push(
      { householdId: this.householdId, memberId },
      { title: n.title, body: n.body, priority: n.priority, ref: n.ref },
    );
    return Promise.resolve(true);
  }
}

/** 同时发给多个通道；任一成功即视为送达。 */
export class FanoutNotifier implements Notifier {
  constructor(private readonly targets: Notifier[]) {}

  async send(memberId: string, n: Notification): Promise<boolean> {
    const results = await Promise.all(
      this.targets.map((t) => t.send(memberId, n).catch(() => false)),
    );
    return results.some(Boolean);
  }
}

/**
 * 通知出口净化（R06 M2）：包在任意通道外层，先把标题/正文里的内部编号、
 * 角标、系统标记去掉再转发。ref 里的 ID 是接线数据（手机据此打开对应对象），不动。
 */
export class SanitizingNotifier implements Notifier {
  constructor(private readonly inner: Notifier) {}

  send(memberId: string, n: Notification): Promise<boolean> {
    return this.inner.send(memberId, {
      ...n,
      title: sanitizeText(n.title),
      body: sanitizeText(n.body),
    });
  }
}
