import { existsSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { parseUserTime, toLocalParts } from '@hearth/core';
import { parse as parseYaml } from 'yaml';
import { z } from 'zod';
import type { DeviceCapability, Scope, Store } from '@hearth/store';

/*
 * 夹具（docs/R05_PLAN.md W5.1）：一条用例开始前家里有什么。
 *
 * 全部写进内存库（`openDatabase(':memory:')`），所以 116 条用例互不影响，也不需要清理。
 * 写入只走 Repository 的正常方法——夹具和真实数据在库里没有任何区别，
 * 评分器因此不需要知道"这条是测试数据"。
 *
 * 另外这里放了**假手机的能力清单**：与 Android 端 W9 的声明逐字对齐
 * （能力 id、动作名、参数名），这样评测台里跑出来的工具名就是真机上会出现的那个：
 * `device_alarm_set`、`device_calendar_write`、`device_notify_show`、`device_open_link`、
 * `device_draft_sms`、`device_contacts_lookup`、`device_location_category`。
 */

const wall = z.string().min(8).max(40);
const memberRef = z.string().max(20).optional().describe('按家人的称呼归属（默认主人自己）');

export const fixtureSchema = z
  .object({
    household: z
      .object({
        name: z.string().max(30).optional(),
        timezone: z.string().max(40).optional(),
        ownerName: z.string().max(20).optional(),
      })
      .strict()
      .optional(),
    members: z
      .array(z.object({ name: z.string().min(1).max(20), role: z.enum(['adult', 'teen', 'child', 'elder']) }).strict())
      .max(8)
      .optional(),
    memories: z
      .array(
        z
          .object({
            content: z.string().min(2).max(500),
            tags: z.array(z.string().max(20)).max(5).optional(),
            shared: z.boolean().optional(),
            owner: memberRef,
          })
          .strict(),
      )
      .max(40)
      .optional(),
    reminders: z
      .array(
        z
          .object({
            title: z.string().min(1).max(100),
            dueAt: wall,
            repeat: z.enum(['none', 'daily', 'weekly', 'monthly', 'yearly']).optional(),
            owner: memberRef,
          })
          .strict(),
      )
      .max(20)
      .optional(),
    matters: z
      .array(
        z
          .object({
            kind: z.enum(['parcel', 'bill', 'trip', 'appointment', 'todo']),
            title: z.string().min(2).max(60),
            detail: z.string().max(300).optional(),
            dueAt: wall.optional(),
            deadlineAt: wall.optional(),
            phase: z.enum(['active', 'decide', 'waiting', 'paused']).optional(),
            nextAction: z.string().max(60).optional(),
            waitingOn: z.string().max(40).optional(),
            dedupeKey: z.string().max(80).optional(),
            steps: z.array(z.string().min(2).max(40)).max(6).optional(),
          })
          .strict(),
      )
      .max(20)
      .optional(),
    calendar: z
      .array(
        z
          .object({
            title: z.string().min(1).max(80),
            start: wall,
            minutes: z.number().int().min(1).max(1440).optional(),
            allDay: z.boolean().optional(),
            location: z.string().max(80).optional(),
            owner: memberRef,
          })
          .strict(),
      )
      .max(20)
      .optional(),
    budgets: z
      .array(z.object({ category: z.string().min(1).max(20), amount: z.number().min(0) }).strict())
      .max(12)
      .optional(),
    txns: z
      .array(
        z
          .object({
            direction: z.enum(['out', 'in']),
            amount: z.number().min(0.01).max(10_000_000),
            category: z.string().min(1).max(20),
            merchant: z.string().max(40).optional(),
            occurredAt: wall,
          })
          .strict(),
      )
      .max(40)
      .optional(),
    observations: z
      .array(
        z
          .object({
            source: z.string().min(1).max(30),
            kind: z.string().min(1).max(30),
            title: z.string().max(60).optional(),
            body: z.string().min(1).max(600),
            at: wall.optional(),
          })
          .strict(),
      )
      .max(20)
      .optional(),
    notes: z.array(z.string().min(4).max(300)).max(10).optional(),
    traits: z
      .array(
        z
          .object({
            kind: z.enum(['fact', 'preference', 'routine', 'decision_style', 'relation', 'goal']),
            key: z.string().min(1).max(30),
            value: z.string().min(1).max(200),
            status: z.enum(['confirmed', 'inferred']).optional(),
          })
          .strict(),
      )
      .max(12)
      .optional(),
    /** 交给管家的图片（多模态用例）：一批一张或多张，ocrText 就是视觉模型的转写 */
    media: z
      .array(
        z
          .object({
            source: z.string().min(1).max(30),
            /** 这批拍的是什么（`{{mediaBatch:电费单}}` 靠它回找） */
            note: z.string().max(60).optional(),
            items: z
              .array(z.object({ ocrText: z.string().max(4000).optional() }).strict())
              .min(1)
              .max(6)
              .optional(),
          })
          .strict(),
      )
      .max(10)
      .optional(),
    /** 主人已经开启的手机能力 id（假手机一定"在线"，动作立刻有回复） */
    grants: z.array(z.string().max(40)).max(14).optional(),
  })
  .strict();

export type FixtureDoc = z.infer<typeof fixtureSchema>;

export const EMPTY_FIXTURE: FixtureDoc = {};

export function loadFixture(dir: string, name: string | undefined): FixtureDoc {
  if (!name) return EMPTY_FIXTURE;
  const file = join(dir, `${name}.yaml`);
  if (!existsSync(file)) {
    throw new Error(`夹具不存在：${file}（用例里 fixture: ${name}）`);
  }
  const parsed = fixtureSchema.safeParse(parseYaml(readFileSync(file, 'utf8')));
  if (!parsed.success) {
    const issues = parsed.error.issues.map((i) => `${i.path.join('.') || '夹具'}：${i.message}`).join('；');
    throw new Error(`夹具 ${file} 不合格：${issues}`);
  }
  return parsed.data;
}

/** 夹具里可被 `{{reminder:物业费}}` 引用的东西：存下 ID 与供匹配的文字。 */
export interface FixtureRef {
  id: string;
  text: string;
}

/** 夹具写入后返回的 ID，供用例里的 `{{memory}}` 一类占位符使用。 */
export interface FixtureIds {
  members: Record<string, string>;
  memory?: string;
  matter?: string;
  reminder?: string;
  trait?: string;
  note?: string;
  mediaBatch?: string;
  /** 一批图片：`{{mediaBatch:电费单}}` */
  mediaBatches: FixtureRef[];
  /** 按标题/内容回找：用例里写 `{{reminder:物业费}}`、`{{matter:快递}}` */
  memories: FixtureRef[];
  matters: FixtureRef[];
  reminders: FixtureRef[];
  notes: FixtureRef[];
  traits: FixtureRef[];
}

export interface ApplyFixtureArgs {
  store: Store;
  scope: Scope;
  timezone: string;
  /** 假时钟给出的"现在"：日历窗口与支出的相对位置要稳定 */
  now: Date;
  doc: FixtureDoc;
}

/** 把夹具写进库。只写，不读——读的部分在评分器里。 */
export function applyFixture({ store, scope, timezone, now, doc }: ApplyFixtureArgs): FixtureIds {
  const ids: FixtureIds = {
    members: {},
    memories: [],
    matters: [],
    reminders: [],
    notes: [],
    traits: [],
    mediaBatches: [],
  };
  const memberIdOf = (who: string | undefined): string => {
    if (!who) return scope.memberId;
    const hit = Object.entries(ids.members).find(([name]) => name === who || name.includes(who));
    return hit ? hit[1] : scope.memberId;
  };

  for (const m of doc.members ?? []) {
    const r = store.members.add(scope.householdId, { name: m.name, role: m.role });
    ids.members[m.name] = r.id;
  }

  for (const mem of doc.memories ?? []) {
    const saved = store.memories.save(
      { householdId: scope.householdId, memberId: memberIdOf(mem.owner) },
      {
        content: mem.content,
        tags: mem.tags,
        visibility: mem.shared ? 'household' : 'private',
        source: 'fixture',
      },
    );
    ids.memory ??= saved.id;
    ids.memories.push({ id: saved.id, text: saved.content });
  }

  for (const rem of doc.reminders ?? []) {
    const created = store.reminders.create(
      { householdId: scope.householdId, memberId: memberIdOf(rem.owner) },
      { title: rem.title, dueAt: parseUserTime(rem.dueAt, timezone), repeat: rem.repeat ?? 'none' },
    );
    ids.reminder ??= created.id;
    ids.reminders.push({ id: created.id, text: created.title });
  }

  for (const mat of doc.matters ?? []) {
    const { matter } = store.matters.upsert(scope, {
      kind: mat.kind,
      title: mat.title,
      detail: mat.detail ?? null,
      dueAt: mat.dueAt ? iso(mat.dueAt, timezone) : null,
      dedupeKey: mat.dedupeKey,
      source: 'fixture',
      fields: mat.steps ? { steps: mat.steps.map((t) => ({ title: t, done: false })) } : {},
      ledger: {
        assignee: 'steward',
        phase: mat.phase ?? 'active',
        nextAction: mat.nextAction ?? null,
        waitingOn: mat.waitingOn ?? null,
        deadlineAt: mat.deadlineAt ? iso(mat.deadlineAt, timezone) : null,
      },
    });
    ids.matter ??= matter.id;
    ids.matters.push({ id: matter.id, text: matter.title });
  }

  const cal = doc.calendar ?? [];
  if (cal.length > 0) {
    const from = new Date(now.getTime() - 30 * 86_400_000);
    const to = new Date(now.getTime() + 90 * 86_400_000);
    const byMember = new Map<string, typeof cal>();
    for (const ev of cal) {
      const key = memberIdOf(ev.owner);
      const list = byMember.get(key) ?? [];
      list.push(ev);
      byMember.set(key, list);
    }
    for (const [memberId, list] of byMember) {
      const s = { householdId: scope.householdId, memberId };
      store.calendar.replaceWindow(
        s,
        from,
        to,
        list.map((ev, i) => {
          const start = parseUserTime(ev.start, timezone);
          return {
            eventId: `fix_${i}`,
            title: ev.title,
            location: ev.location ?? null,
            startAt: start.toISOString(),
            endAt: new Date(start.getTime() + (ev.minutes ?? 60) * 60_000).toISOString(),
            allDay: ev.allDay ?? false,
          };
        }),
      );
    }
  }

  for (const b of doc.budgets ?? []) store.budgets.set(scope, b.category, b.amount);

  for (const t of doc.txns ?? []) {
    store.finance.addFromSignal(scope, {
      direction: t.direction,
      amount: t.amount,
      category: t.category,
      merchant: t.merchant,
      occurredAt: iso(t.occurredAt, timezone),
      note: 'fixture',
    });
  }

  for (const o of doc.observations ?? []) {
    store.observations.add(scope, {
      source: o.source,
      kind: o.kind,
      title: o.title ?? null,
      body: o.body,
      occurredAt: o.at ? iso(o.at, timezone) : now.toISOString(),
    });
  }

  for (const n of doc.notes ?? []) {
    const saved = store.steward.addNote(scope, n, 'owner');
    ids.note ??= saved.id;
    ids.notes.push({ id: saved.id, text: saved.content });
  }

  for (const t of doc.traits ?? []) {
    const saved = store.traits.upsert(scope, {
      kind: t.kind,
      key: t.key,
      value: t.value,
      confidence: 1,
      status: t.status ?? 'confirmed',
      evidence: [{ type: 'owner', note: 'fixture', at: now.toISOString() }],
    });
    ids.trait ??= saved.id;
    ids.traits.push({ id: saved.id, text: saved.key });
  }

  const media = doc.media ?? [];
  media.forEach((batch, bi) => {
    const items: Array<{ ocrText?: string }> = batch.items ?? [{}];
    const created = store.media.createBatch(scope, {
      source: batch.source,
      note: batch.note ?? undefined,
      items: items.map((it, i) => ({
        // 真机上传的是图片指纹；夹具用批次号+序号凑个不会相撞的占位指纹
        sha256: `fixture${String(bi).padStart(2, '0')}${String(i).padStart(2, '0')}`,
        mime: 'image/jpeg',
        ocrText: it.ocrText ?? null,
      })),
    });
    // 转写在真机上是视觉模型做的；夹具直接把 ocrText 写进去，并把每张标成已完成，
    // 这样 doc_ingest 走的就是「批次已转写好」那条真实路径。
    for (const item of created.items) store.media.updateItem(item.id, { status: 'done' });
    const anyText = items.some((it) => (it.ocrText ?? '').length > 0);
    store.media.finishBatch(created.id, anyText ? 'done' : 'failed', null, null);
    ids.mediaBatch ??= created.id;
    ids.mediaBatches.push({ id: created.id, text: batch.note ?? batch.source });
  });

  for (const cap of doc.grants ?? []) store.grants.set(scope, cap, true);

  return ids;
}

/** 墙钟串 → 库里的 ISO（UTC）串。 */
function iso(wallClock: string, timezone: string): string {
  return parseUserTime(wallClock, timezone).toISOString();
}

/**
 * `{{reminder:物业费}}` 一类带关键字的引用：按前缀找那一类，再看标题/内容里包不包含关键字。
 * 用例里不该抄死 ID（ID 是夹具跑出来的），但可以说“那条物业费的提醒”。
 */
export function fixtureLookup(ids: FixtureIds): (key: string) => string | undefined {
  const groups: Array<[string, readonly FixtureRef[]]> = [
    ['memory', ids.memories],
    ['matter', ids.matters],
    ['reminder', ids.reminders],
    ['note', ids.notes],
    ['trait', ids.traits],
    ['mediaBatch', ids.mediaBatches],
  ];
  return (key: string): string | undefined => {
    const at = key.indexOf(':');
    if (at < 0) return undefined;
    const kind = key.slice(0, at);
    const kw = key.slice(at + 1);
    if (!kw) return undefined;
    const group = groups.find(([name]) => name === kind)?.[1];
    return group?.find((x) => x.text.includes(kw))?.id;
  };
}

/** 库里的 ISO 时间 → 家庭时区墙钟（评分时比较"到没到这天这点"用）。 */
export function wallOf(isoText: string, timezone: string): string {
  const p = toLocalParts(new Date(isoText), timezone);
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${p.year}-${pad(p.month)}-${pad(p.day)} ${pad(p.hour)}:${pad(p.minute)}`;
}

/**
 * 假手机上报的能力清单：与 `apps/android/core/signals` 里的声明逐字对齐。
 * 服务端 `deviceTools()` 据此生成工具，所以评测台里的工具名 = 真机上的工具名。
 */
export const DEVICE_CAPABILITIES: DeviceCapability[] = [
  {
    id: 'alarm',
    kind: 'tool',
    title: '闹钟',
    description: '替你在手机上设系统闹钟',
    permitted: true,
    actions: [
      {
        name: 'set',
        description: '设一个系统闹钟（24 小时内的某个时刻）',
        risk: 'write',
        params: {
          type: 'object',
          properties: {
            at: { type: 'string', description: '响铃时间，本地时间 YYYY-MM-DD HH:mm' },
            label: { type: 'string', description: '闹钟标签' },
          },
          required: ['at', 'label'],
        },
      },
    ],
  },
  {
    id: 'calendar',
    kind: 'both',
    title: '手机日历',
    description: '看到未来 30 天的日程；可以替你添加日程',
    permitted: true,
    actions: [
      {
        name: 'write',
        description: '在手机日历里写一条日程（写完会回读核对）',
        risk: 'write',
        params: {
          type: 'object',
          properties: {
            title: { type: 'string', description: '日程标题' },
            start: { type: 'string', description: '开始时间 YYYY-MM-DD HH:mm' },
            minutes: { type: 'integer', description: '时长（分钟）' },
            location: { type: 'string', description: '地点' },
          },
          required: ['title', 'start'],
        },
      },
      {
        name: 'free_busy',
        description: '查某段时间里手机日历上已有的安排',
        risk: 'read',
        params: {
          type: 'object',
          properties: {
            from: { type: 'string', description: '开始' },
            to: { type: 'string', description: '结束' },
          },
          required: ['from', 'to'],
        },
      },
    ],
  },
  {
    id: 'notify',
    kind: 'tool',
    title: '本机通知',
    description: '管家直接在手机上弹通知',
    permitted: true,
    actions: [
      {
        name: 'show',
        description: '在主人手机上弹一条通知',
        risk: 'write',
        params: {
          type: 'object',
          properties: {
            title: { type: 'string', description: '标题' },
            body: { type: 'string', description: '内容' },
          },
          required: ['title'],
        },
      },
    ],
  },
  {
    id: 'open',
    kind: 'tool',
    title: '打开缴费页',
    description: '只允许银行、支付、政务的官方地址；打开到确认页为止，不代点确认',
    permitted: true,
    actions: [
      {
        name: 'link',
        description: '打开一个缴费 / 政务 / 银行页面或深链。不点确认、不付款',
        risk: 'external',
        params: {
          type: 'object',
          properties: {
            url: { type: 'string', description: 'https 网址或 alipays://、weixin:// 深链' },
            why: { type: 'string', description: '为什么要打开它' },
          },
          required: ['url'],
        },
      },
      {
        name: 'allowed',
        description: '看管家能打开哪些网站（白名单范围）',
        risk: 'read',
        params: { type: 'object', properties: {}, required: [] },
      },
    ],
  },
  {
    id: 'draft',
    kind: 'tool',
    title: '起草与打开',
    description: '把短信、邮件、电话准备好并打开，由主人按发送',
    permitted: true,
    actions: [
      {
        name: 'sms',
        description: '打开短信，收件人和内容已填好（不发送，由主人按发送）',
        risk: 'external',
        params: {
          type: 'object',
          properties: {
            text: { type: 'string', description: '短信内容' },
            to: { type: 'string', description: '手机号' },
            contact: { type: 'string', description: '联系人姓名' },
          },
          required: ['text'],
        },
      },
      {
        name: 'email',
        description: '打开邮件 App，收件人、主题、正文已填好（主人按发送）',
        risk: 'external',
        params: {
          type: 'object',
          properties: {
            to: { type: 'string', description: '邮箱' },
            subject: { type: 'string', description: '主题' },
            body: { type: 'string', description: '正文' },
          },
          required: ['to', 'subject', 'body'],
        },
      },
    ],
  },
  {
    id: 'contacts',
    kind: 'tool',
    title: '通讯录',
    description: '按名字查联系人，只回姓名和号码后 4 位',
    permitted: true,
    actions: [
      {
        name: 'lookup',
        description: '按名字查联系人（只返回姓名 + 手机号末 4 位）',
        risk: 'read',
        params: {
          type: 'object',
          properties: { name: { type: 'string', description: '名字或备注' } },
          required: ['name'],
        },
      },
    ],
  },
  {
    id: 'location',
    kind: 'tool',
    title: '位置',
    description: '知道主人在家 / 在公司 / 外出，不上传坐标',
    permitted: true,
    actions: [
      {
        name: 'category',
        description: '主人在家、在公司，还是外出（只有类别）',
        risk: 'read',
        params: { type: 'object', properties: {}, required: [] },
      },
    ],
  },
];

/** 假手机对各动作的默认回复（用例可以用 device.answers 覆盖）。 */
export const DEVICE_ANSWERS: Record<string, string> = {
  'alarm.set': '已设好闹钟：07:00 出门接孩子',
  'calendar.write': '已写入手机日历并回读核对：明天 09:00 复查',
  'calendar.free_busy': '这段时间里已有：10:00 家长会上午；15:00 牙医复诊',
  'notify.show': '已在手机上弹出通知',
  'open.link': '已在主人手机上打开「国家电网」的缴费页，停在待确认页面',
  'open.allowed': '只允许银行、支付、政务的官方域名与支付宝 / 微信深链',
  'draft.sms': '已打开短信并填好内容，等主人按发送',
  'draft.email': '已打开邮件并填好正文，等主人按发送',
  'contacts.lookup': '王老师（尾号 8823）',
  'location.category': '在家',
};

/** 假手机：把清单写进 device_manifest，并开启用例要求的能力。 */
export function applyDevice(
  store: Store,
  scope: Scope,
  enable: readonly string[],
  manifest: readonly DeviceCapability[] = DEVICE_CAPABILITIES,
): void {
  store.deviceManifests.put(scope, 'tok_workbench', [...manifest]);
  for (const id of enable) store.grants.set(scope, id, true);
}
