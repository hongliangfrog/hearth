import { createHash } from 'node:crypto';
import type { Logger } from '@hearth/core';
import { formatLocal, parseUserTime } from '@hearth/core';
import type {
  AppointmentFields,
  BillFields,
  Extraction,
  ParcelFields,
  PaymentFields,
  RawSignal,
  TripFields,
} from '@hearth/signals';
import { extract, isOtp } from '@hearth/signals';
import type { Matter, MatterUpsert, Scope, Store, Txn } from '@hearth/store';
import { categorize, isSubscription } from './categories.js';
import { deadlineLocal, deadlineMatterText, extractDeadline } from './deadline-signals.js';
import { parseQuickReminder } from './quick-reminder.js';

export interface IngestResult {
  accepted: number;
  duplicates: number;
  dropped: number;
  matters: Array<{ id: string; kind: string; title: string; created: boolean }>;
}

/** 事务状态变化时的回调（主动引擎据此生成推送）。 */
export type MatterListener = (scope: Scope, matter: Matter, created: boolean) => void;

/** 新记一笔账时的回调（主动引擎据此检查异常扣费、自动续费）。 */
export type PaymentListener = (
  scope: Scope,
  p: {
    signalId: string;
    amount: number;
    merchant?: string;
    direction: 'out' | 'in';
    subscription: boolean;
  },
) => void;

/**
 * 信号接入：抽取 → 存信号 → 生成或合并事务 / 记账。
 * 规则优先（快、准、不依赖模型）；规则识别不了的记为 other，只保存原文，不生成事务。
 */
export class SignalIngestor {
  constructor(
    private readonly deps: {
      store: Store;
      logger: Logger;
      timezone: string;
      now?: () => Date;
      onMatter?: MatterListener;
      onPayment?: PaymentListener;
      /** 新记一笔账后（洞察引擎据此检查重复扣款） */
      onTxn?: (scope: Scope, txn: Txn) => void;
      /** E3：每条新入库的信号抽取完成后（事实层据此入账）。不得抛错影响接入。 */
      onExtracted?: (scope: Scope, raw: RawSignal, extraction: Extraction) => void;
    },
  ) {}

  /**
   * 随手交给管家（docs/BUTLER_UPGRADE.md 3.5）：分享或手动记录的一段文字。
   * 规则能识别的照常处理（快递、账单、行程、预约、动账）；识别不了的生成一条“待办”事务，不丢。
   */
  capture(
    scope: Scope,
    deviceTokenId: string,
    input: { text: string; source: 'share' | 'manual'; at?: Date },
  ): { kind: string; matter?: { id: string; title: string }; dueAt?: string; repeat?: string } {
    // 一句话建提醒（R003）：命中触发词且能解析出时间，直接建提醒，不经模型
    if (input.source === 'manual') {
      const quick = parseQuickReminder(input.text, input.at ?? this.clock(), this.deps.timezone);
      if (quick) {
        const r = this.deps.store.reminders.create(scope, {
          title: quick.title,
          dueAt: quick.dueAt,
          repeat: quick.repeat,
        });
        this.deps.store.journal.add(scope, {
          at: this.clock(),
          kind: 'reminder.created',
          summary: `建了提醒：${r.title}（${formatLocal(quick.dueAt, this.deps.timezone)}）`,
          undo: { type: 'reminder', reminderId: r.id },
        });
        return {
          kind: 'reminder',
          matter: { id: r.id, title: r.title },
          dueAt: r.dueAt,
          repeat: r.repeat,
        };
      }
    }
    const at = (input.at ?? (this.deps.now ?? (() => new Date()))()).toISOString();
    const sourceId = `${input.source}:${createHash('sha256').update(input.text).digest('hex').slice(0, 24)}`;
    const r = this.ingest(scope, deviceTokenId, [
      { sourceId, source: input.source, text: input.text, receivedAt: at },
    ]);
    const summary = input.text.replace(/\s+/g, ' ').trim();
    this.deps.store.journal.add(scope, {
      at: this.clock(),
      kind: 'capture',
      summary: `收下：${summary.slice(0, 60)}${summary.length > 60 ? '…' : ''}`,
    });
    const first = r.matters[0];
    if (first) return { kind: first.kind, matter: { id: first.id, title: first.title } };
    if (r.dropped > 0) return { kind: 'dropped' };
    // 动账已记账，不再生成待办
    if (r.accepted > 0 && this.lastKind(scope, sourceId) === 'payment') return { kind: 'payment' };
    // 账单、缴费、预约、证件类文字（需求 8.2）：抽出"过了就出事"的日期，写入 deadline_at，接入截止兜底
    const hit = extractDeadline(input.text, this.today());
    const deadlineIso = hit ? this.localToIso(deadlineLocal(hit)) : null;
    const text = hit ? deadlineMatterText(hit) : undefined;
    const { matter, created } = this.deps.store.matters.upsert(scope, {
      kind: hit ? (hit.kind === 'fee' || hit.kind === 'rent' ? 'bill' : 'todo') : 'todo',
      title: text?.title ?? summary.slice(0, 40) + (summary.length > 40 ? '…' : ''),
      detail: text?.detail ?? (summary.length > 40 ? summary.slice(0, 300) : null),
      dueAt: deadlineIso,
      fields: {
        text: input.text.slice(0, 2000),
        ...(hit ? { deadlineKind: hit.kind, amount: hit.amount } : {}),
      },
      dedupeKey: hit ? `todo:deadline:${hit.what}:${hit.date}` : `todo:${sourceId}`,
      source: input.source,
      ledger: deadlineIso ? { deadlineAt: deadlineIso } : undefined,
    });
    if (created) this.deps.onMatter?.(scope, matter, true);
    // 报的是落库那一行的 kind，不是写死的 'todo'：抽到缴费截止就存成 bill，
    // 回给手机上的类别和事务列表不一致，界面上就会“说是待办、翻出来是账单”。
    return { kind: matter.kind, matter: { id: matter.id, title: matter.title } };
  }

  private lastKind(scope: Scope, sourceId: string): string | undefined {
    return this.deps.store.db
      .prepare<
        [string, string, string],
        { kind: string }
      >('SELECT kind FROM signal WHERE household_id = ? AND owner_member_id = ? AND source_id = ? ORDER BY received_at DESC LIMIT 1')
      .get(scope.householdId, scope.memberId, sourceId)?.kind;
  }

  private clock(): Date {
    return (this.deps.now ?? (() => new Date()))();
  }

  private today(): string {
    const now = (this.deps.now ?? (() => new Date()))();
    return formatLocal(now, this.deps.timezone).slice(0, 10);
  }

  ingest(scope: Scope, deviceTokenId: string, signals: RawSignal[]): IngestResult {
    const result: IngestResult = { accepted: 0, duplicates: 0, dropped: 0, matters: [] };
    const ctx = { today: this.today() };

    for (const raw of signals) {
      const text = [raw.title, raw.text].filter(Boolean).join(' ');
      // 手机端已丢弃验证码；服务端再兜底一次，绝不存储
      if (isOtp(text)) {
        result.dropped++;
        continue;
      }
      const extraction = extract(text, ctx);
      const stored = this.deps.store.signals.insert(scope, {
        deviceTokenId,
        source: raw.source,
        sourceId: raw.sourceId,
        sender: raw.sender,
        title: raw.title,
        text: raw.text,
        kind: extraction.kind,
        fields: extraction.fields as Record<string, unknown>,
        receivedAt: raw.receivedAt,
      });
      if (!stored) {
        result.duplicates++;
        continue;
      }
      result.accepted++;
      try {
        this.deps.onExtracted?.(scope, raw, extraction);
      } catch (err) {
        this.deps.logger.warn({ err: String(err) }, '事实入账失败（不影响信号接入）');
      }

      if (extraction.kind === 'payment') {
        this.recordPayment(scope, stored.id, extraction.fields, text, raw.receivedAt);
        // 还款成功：关闭对应账单
        if (/还款成功|已还清|自动还款成功|缴费成功/.test(text))
          this.closeBills(scope, extraction.fields);
        continue;
      }

      const upsert = this.toMatter(extraction, raw);
      if (!upsert) continue;
      const { matter, created, changed } = this.deps.store.matters.upsert(scope, upsert);
      this.deps.store.signals.linkMatter(stored.id, matter.id);
      if (matter.status !== 'open') this.deps.store.nudges.cancelForMatter(matter.id);
      // 管家日志：新识别的事、自动结案的事（例如快递签收）
      if (created && matter.status === 'open') {
        this.deps.store.journal.add(scope, {
          at: this.clock(),
          kind: 'matter.created',
          summary: `识别到：${matter.title}${matter.detail ? `（${matter.detail}）` : ''}`,
          matterId: matter.id,
          undo: { type: 'matter_create', matterId: matter.id },
        });
      } else if (changed && matter.status === 'done' && upsert.close) {
        this.deps.store.journal.add(scope, {
          at: this.clock(),
          kind: 'matter.closed',
          summary: `已结案：${matter.title}`,
          matterId: matter.id,
          undo: { type: 'matter_close', matterId: matter.id },
        });
      }
      if (changed) {
        result.matters.push({ id: matter.id, kind: matter.kind, title: matter.title, created });
        this.deps.onMatter?.(scope, matter, created);
      }
    }
    return result;
  }

  private localToIso(local: string | undefined): string | null {
    if (!local) return null;
    try {
      return parseUserTime(local, this.deps.timezone).toISOString();
    } catch {
      return null;
    }
  }

  /** 抽取结果 → 事务。dedupeKey 决定同一件事的多条信号如何合并。 */
  private toMatter(e: Extraction, raw: RawSignal): MatterUpsert | undefined {
    switch (e.kind) {
      case 'parcel':
        return this.parcel(e.fields, raw);
      case 'bill':
        return this.bill(e.fields);
      case 'trip':
        return this.trip(e.fields);
      case 'appointment':
        return this.appointment(e.fields);
      default:
        return undefined;
    }
  }

  private parcel(f: ParcelFields, raw: RawSignal): MatterUpsert | undefined {
    // 合并依据：运单号 > 取件码 > 同一驿站当天。都没有时不生成事务（例如只说“派送中”）
    const day = raw.receivedAt.slice(0, 10);
    const key = f.tracking
      ? `parcel:t:${f.tracking}`
      : f.code
        ? `parcel:c:${f.code}`
        : f.station
          ? `parcel:s:${f.station}:${day}`
          : undefined;
    if (!key) return undefined;
    const where = f.station ?? f.carrier ?? '快递';
    const title =
      f.state === 'signed'
        ? `${f.carrier ?? ''}快递已签收`
        : f.state === 'arrived'
          ? `取快递 · ${where}`
          : `${f.carrier ?? ''}快递派送中`;
    return {
      kind: 'parcel',
      title,
      detail: f.code ? `取件码 ${f.code}` : null,
      fields: { ...f },
      dedupeKey: key,
      close: f.state === 'signed',
    };
  }

  private bill(f: BillFields): MatterUpsert | undefined {
    const due = f.dueDate ? this.localToIso(`${f.dueDate} 20:00`) : null;
    const issuer = f.issuer ?? '账单';
    const key = `bill:${issuer}:${f.cardTail ?? ''}:${f.dueDate ?? ''}`;
    const amount =
      f.amount !== undefined
        ? `¥${f.amount.toLocaleString('zh-CN', { minimumFractionDigits: 2 })}`
        : '';
    return {
      kind: 'bill',
      title: `还款 · ${issuer}${f.cardTail ? `（${f.cardTail}）` : ''}`,
      detail:
        [amount, f.dueDate ? `${f.dueDate.slice(5).replace('-', '月')}日到期` : '']
          .filter(Boolean)
          .join(' · ') || null,
      dueAt: due,
      fields: { ...f },
      dedupeKey: key,
      // 还款日就是硬截止：逾期会影响征信，进入 7/3/1 天兜底（TAKEOVER.md B3）
      ledger: due ? { deadlineAt: due } : undefined,
    };
  }

  private trip(f: TripFields): MatterUpsert | undefined {
    const departIso = this.localToIso(f.departAt);
    const route = [f.from, f.to].filter(Boolean).join(' → ');
    return {
      kind: 'trip',
      title: `${f.mode === 'train' ? '火车' : '航班'} ${f.number}${route ? ` · ${route}` : ''}`,
      detail:
        [f.departAt ? `${f.departAt.slice(5)} 出发` : '', f.seat, f.gate ? `检票口 ${f.gate}` : '']
          .filter(Boolean)
          .join(' · ') || null,
      dueAt: departIso,
      fields: { ...f },
      dedupeKey: `trip:${f.number}:${f.departAt?.slice(0, 10) ?? ''}`,
      // 发车/起飞时间就是硬截止：误了出行出事，进入截止兜底
      ledger: departIso ? { deadlineAt: departIso } : undefined,
    };
  }

  private appointment(f: AppointmentFields): MatterUpsert | undefined {
    const at = this.localToIso(f.at);
    const who = [f.org, f.dept].filter(Boolean).join(' ');
    return {
      kind: 'appointment',
      title: `预约 · ${who || '待确认'}`,
      detail: f.at ? `${f.at.slice(5)}` : null,
      dueAt: at,
      fields: { ...f },
      dedupeKey: `appt:${f.org ?? ''}:${f.at ?? ''}`,
      // 预约时间就是硬截止：错过作废或收违约金，进入截止兜底
      ledger: at ? { deadlineAt: at } : undefined,
    };
  }

  private recordPayment(
    scope: Scope,
    signalId: string,
    f: PaymentFields,
    text: string,
    receivedAt: string,
  ): void {
    const txn = this.deps.store.finance.addFromSignal(scope, {
      signalId,
      direction: f.direction,
      amount: f.amount,
      merchant: f.merchant,
      category: f.direction === 'in' ? '收入' : categorize(f.merchant, text),
      cardTail: f.cardTail,
      occurredAt: receivedAt,
    });
    if (txn) {
      const yuan = `¥${txn.amount.toLocaleString('zh-CN', { minimumFractionDigits: 2 })}`;
      this.deps.store.journal.add(scope, {
        at: this.clock(),
        kind: 'txn.recorded',
        summary:
          txn.direction === 'in'
            ? `记账：收入 ${yuan}${txn.merchant ? ` · ${txn.merchant}` : ''}`
            : `记账：${txn.category} ${yuan}${txn.merchant ? ` · ${txn.merchant}` : ''}`,
        undo: { type: 'txn', txnId: txn.id },
      });
      this.deps.onTxn?.(scope, txn);
      this.deps.onPayment?.(scope, {
        signalId,
        amount: f.amount,
        merchant: f.merchant,
        direction: f.direction,
        subscription: isSubscription(f.merchant, text),
      });
    }
  }

  /** 收到“还款成功”后，关闭同一尾号（或同一发卡行）仍未完成的账单。 */
  private closeBills(scope: Scope, f: PaymentFields): void {
    for (const m of this.deps.store.matters.list(scope, { kind: 'bill' })) {
      const tail = m.fields['cardTail'];
      if (f.cardTail && tail && tail !== f.cardTail) continue;
      this.deps.store.matters.setStatus(scope, m.id, 'done');
      this.deps.store.nudges.cancelForMatter(m.id);
      this.deps.store.journal.add(scope, {
        at: this.clock(),
        kind: 'matter.closed',
        summary: `收到还款成功通知，已结案：${m.title}`,
        matterId: m.id,
        undo: { type: 'matter_close', matterId: m.id },
      });
      this.deps.logger.debug({ matter: m.id }, '收到还款成功信号，账单结案');
    }
  }
}
