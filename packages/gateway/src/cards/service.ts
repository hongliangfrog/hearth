import { createHash } from 'node:crypto';
import type { Card, CardInput, Logger } from '@hearth/core';
import { cardInputSchema, sanitizeCard } from '@hearth/core';
import type { Scope, Store } from '@hearth/store';
import type { z } from 'zod';

/**
 * 卡片呈现的落库前置（SPEC §10.4）：校验 → 净化 → 静默 → 同 topic 合并 → Today 限量 → 入库。
 * 一切"该不该出这张卡"的判断都在这里，引擎只负责描述要呈现什么。
 */
export type PresentResult = { ok: true; card: Card; merged: boolean } | { ok: false; error: string };

/** 同一 surface=today 最多同时展示几张 active 卡。 */
const TODAY_CAP = 6;

/** 把 zod 校验问题压成一句给模型看的中文（路径 + 原因），让它改了再调（不做截断）。 */
function issuesToText(err: z.ZodError): string {
  const parts = err.issues.slice(0, 3).map((i) => {
    const path = i.path.join('.') || '字段';
    if (i.code === 'too_big') {
      const unit = i.type === 'array' ? '项' : '字';
      return `${path} 超出上限（最多 ${String(i.maximum)} ${unit}）`;
    }
    if (i.code === 'too_small') {
      const unit = i.type === 'array' ? '项' : '字';
      return `${path} 太少（至少 ${String(i.minimum ?? 1)} ${unit}）`;
    }
    if (i.code === 'invalid_type') return `${path} 缺失或类型不对`;
    if (i.code === 'unrecognized_keys') {
      return `不认识的字段：${(i.keys ?? []).join('、')}（卡片字段以 schema 为准）`;
    }
    if (i.code === 'invalid_enum_value') return `${path} 只能取 ${(i.options ?? []).join(' | ')}`;
    if (i.code === 'invalid_string') return `${path} 格式不对`;
    return `${path}：${i.message}`;
  });
  return parts.join('；');
}

/**
 * 内容指纹：headline + 所有可见 chip/文字（SPEC §10.4 简化为 headline + 各行 chip.text）。
 * 用于 until_change 静默——被关的那张卡内容没变就继续静默，变了才重新出。
 * 导出供 ActionDispatcher 处理 dismiss 动作时复用。
 */
export function cardFingerprint(card: CardInput): string {
  const chips: string[] = [card.headline];
  for (const b of card.blocks) {
    if (b.type === 'rows') for (const r of b.rows) chips.push(r.chip?.text ?? '');
    else if (b.type === 'note') chips.push(b.text);
    else if (b.type === 'status' || b.type === 'focus') chips.push(b.title);
    else chips.push(...b.items.map((m) => m.value));
  }
  return createHash('sha1').update(chips.join('\u0001')).digest('hex').slice(0, 12);
}

export class CardService {
  constructor(private readonly o: { store: Store; logger: Logger; now: () => Date }) {}

  /** 校验 → 净化 → 静默 → 同 topic 合并 → Today 限量 → 入库。 */
  present(
    scope: Scope,
    raw: unknown,
    meta: {
      surface: 'today' | 'chat' | 'notify';
      engineId: string | null;
      conversationId: string | null;
    },
  ): PresentResult {
    const parsed = cardInputSchema.safeParse(raw);
    if (!parsed.success) return { ok: false, error: issuesToText(parsed.error) };

    // 只净化给主人看的文字；结构、ref.id、args 一律不动（sanitizeCard 已保证）。
    const clean = sanitizeCard(parsed.data) as CardInput;
    const now = this.o.now();

    // ---- 静默：主人说过"这个先不看了" ----
    const mute = this.o.store.cards.muteOf(scope, clean.topic);
    if (mute) {
      const muted =
        mute.mode === 'topic' ||
        (mute.mode === '24h' && (mute.untilAt === null || new Date(mute.untilAt) > now)) ||
        (mute.mode === 'until_change' && mute.fingerprint === cardFingerprint(clean));
      if (muted) {
        this.o.logger.debug({ topic: clean.topic, mode: mute.mode }, '卡片被静默');
        return { ok: false, error: '主人已经说过这个先不看了' };
      }
    }

    // ---- 同 topic 24 小时内的上一张 ----
    const prev = this.o.store.cards.latestByTopic(
      scope,
      clean.topic,
      new Date(now.getTime() - 24 * 3600_000).toISOString(),
    );
    if (prev?.status === 'dismissed') {
      return { ok: false, error: '这个主题的卡片主人刚关过，24 小时内不再重复出' };
    }
    if (prev?.status === 'active') {
      this.o.store.cards.updatePayload(scope, prev.id, clean, clean.priority);
      const mergedCard = this.o.store.cards.get(scope, prev.id);
      if (!mergedCard) return { ok: false, error: '卡片合并后读取失败' };
      this.o.logger.debug({ card: mergedCard.id, topic: clean.topic }, '同主题卡片已合并更新');
      return { ok: true, card: mergedCard, merged: true };
    }

    // ---- Today 版面限量：宁可少出，也不堆满 ----
    if (meta.surface === 'today') {
      const active = this.o.store.cards.listActive(scope, 'today', TODAY_CAP, now);
      if (active.length >= TODAY_CAP) {
        const sixth = active[active.length - 1];
        if (sixth !== undefined && clean.priority < sixth.priority) {
          return { ok: false, error: '今天的卡片已经够多了，这张优先级不够高，先不出' };
        }
      }
    }

    const card = this.o.store.cards.create(scope, {
      topic: clean.topic,
      surface: meta.surface,
      payload: clean,
      priority: clean.priority,
      sourceEngine: meta.engineId,
      conversationId: meta.conversationId,
      expiresAt: clean.expiresAt ?? null,
    });
    return { ok: true, card, merged: false };
  }

  /** 某 surface 上仍有效的卡（手机拉取 Today / 聊天历史）。 */
  list(scope: Scope, surface: 'today' | 'chat', limit: number): Card[] {
    return this.o.store.cards.listActive(scope, surface, limit, this.o.now());
  }
}
