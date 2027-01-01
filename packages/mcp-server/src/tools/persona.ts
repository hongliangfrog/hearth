import { HearthError } from '@hearth/core';
import { PRIVATE_DATA_MARKER } from '@hearth/privacy';
import type { Store } from '@hearth/store';
import { z } from 'zod';
import { enabledCapabilities } from '../capabilities.js';
import { defineTool } from '../tool.js';
import type { ToolContext } from '../tool.js';

/*
 * “管家眼中的我”（docs/BENCHMARK.md T2，对标 Muse 的“懂你”）：每位成员一份简短画像，
 * 由管家从对话和观察中自己总结，主人可以在 App 里查看、修改。每次对话都会带上。
 * 与记忆的区别：记忆是一条条事实；画像是管家对“这个人”的整体理解，保持简短、随时更新。
 *
 * 天气（T3）：服务端能力 weather，主人开启后可用。
 */

/** 画像的固定栏目。栏目固定、内容自由，界面和提示都据此展示。 */
export const PERSONA_FIELDS = [
  '称呼',
  '作息',
  '饮食口味',
  '家人',
  '在操心的事',
  '说话偏好',
  '其他',
] as const;
export type PersonaField = (typeof PERSONA_FIELDS)[number];

export const personaCategory = (memberId: string) => `persona:${memberId}`;

/** 读取某位成员的画像（只含有内容的栏目，按固定顺序）。 */
export function readPersona(
  store: Store,
  householdId: string,
  memberId: string,
): Array<{ field: string; value: string }> {
  const cat = personaCategory(memberId);
  const facts = store.profile.all(householdId).filter((f) => f.category === cat);
  return PERSONA_FIELDS.map((field) => ({
    field,
    value: facts.find((f) => f.key === field)?.value ?? '',
  })).filter((x) => x.value);
}

/** 画像注入对话情境的一行（没有内容时返回 undefined）。 */
export function personaLine(
  store: Store,
  householdId: string,
  memberId: string,
): string | undefined {
  const p = readPersona(store, householdId, memberId);
  return p.length
    ? `你眼中的主人：${p.map((x) => `${x.field}：${x.value}`).join('；')}`
    : undefined;
}

const scopeOf = (ctx: ToolContext) => ({ householdId: ctx.householdId, memberId: ctx.memberId });

export const personaUpdate = defineTool({
  name: 'persona_update',
  title: '更新“我眼中的主人”',
  description:
    '更新你对主人的整体理解（画像），以后每次对话都会带上。栏目：' +
    PERSONA_FIELDS.join('、') +
    '。每栏一两句，写结论不写过程，例如 作息=“工作日 7 点起，11 点半睡，周末晚起”。' +
    '从对话、反馈、观察里确实看出规律时再更新；内容变了就整栏改写，不要无限追加。value 为空表示清掉这一栏。' +
    '一条条具体事实（过敏、生日、车牌）仍用 memory_save。',
  domain: 'persona',
  risk: 'write',
  external: false,
  reversible: true,
  input: {
    field: z.enum(PERSONA_FIELDS).describe('栏目'),
    value: z.string().max(200).describe('这一栏的新内容；空字符串表示清掉'),
  },
  run(args, ctx) {
    ctx.store.profile.set(ctx.householdId, [
      { category: personaCategory(ctx.memberId), key: args.field, value: args.value },
    ]);
    return {
      text: args.value.trim()
        ? `已更新“${args.field}”：${args.value.trim()}`
        : `已清掉“${args.field}”。`,
      ...(args.value.trim()
        ? {
            card: {
              kind: 'memory' as const,
              title: `${args.field}：${args.value.trim()}`,
              subtitle: '管家眼中的你',
            },
          }
        : {}),
    };
  },
});

// ---------------------------------------------------------------------------
// 天气（Open-Meteo：免费、免密钥；只发送地名或经纬度）
// ---------------------------------------------------------------------------

const WMO: Record<number, string> = {
  0: '晴',
  1: '晴间多云',
  2: '多云',
  3: '阴',
  45: '雾',
  48: '雾凇',
  51: '毛毛雨',
  53: '毛毛雨',
  55: '毛毛雨',
  61: '小雨',
  63: '中雨',
  65: '大雨',
  66: '冻雨',
  67: '冻雨',
  71: '小雪',
  73: '中雪',
  75: '大雪',
  77: '雪粒',
  80: '阵雨',
  81: '阵雨',
  82: '强阵雨',
  85: '阵雪',
  86: '强阵雪',
  95: '雷阵雨',
  96: '雷阵雨伴冰雹',
  99: '强雷阵雨伴冰雹',
};

interface Daily {
  time: string[];
  weather_code: number[];
  temperature_2m_max: number[];
  temperature_2m_min: number[];
  precipitation_probability_max: Array<number | null>;
}

/** 把 Open-Meteo 的逐日预报写成几行中文。导出供测试。 */
export function describeForecast(place: string, d: Daily): string {
  const lines = d.time.map((day, i) => {
    const code = d.weather_code[i] ?? 0;
    const rain = d.precipitation_probability_max[i];
    return `- ${day.slice(5)} ${WMO[code] ?? '未知'} ${Math.round(d.temperature_2m_min[i] ?? 0)}~${Math.round(d.temperature_2m_max[i] ?? 0)}℃${rain !== null && rain !== undefined ? ` 降水概率 ${rain}%` : ''}`;
  });
  return `${place}天气：\n${lines.join('\n')}`;
}

async function geocode(
  name: string,
): Promise<{ name: string; lat: number; lon: number } | undefined> {
  const url = `https://geocoding-api.open-meteo.com/v1/search?count=1&language=zh&name=${encodeURIComponent(name)}`;
  const res = await fetch(url, { signal: AbortSignal.timeout(10_000) });
  if (!res.ok) return undefined;
  const j = (await res.json()) as {
    results?: Array<{ name: string; latitude: number; longitude: number; admin1?: string }>;
  };
  const r = j.results?.[0];
  return r
    ? {
        name: r.admin1 && r.admin1 !== r.name ? `${r.admin1}${r.name}` : r.name,
        lat: r.latitude,
        lon: r.longitude,
      }
    : undefined;
}

export const weatherQuery = defineTool({
  name: 'weather_query',
  title: '查天气',
  description:
    '查某地未来几天的天气（温度、天气、降水概率）。主人问要不要带伞、穿什么、适不适合出门，或者你安排出门、晾晒、接送时参考。' +
    '需要主人开启“天气”。不传地点时用家庭档案或画像里的城市；都没有时请主人告诉你住在哪个城市。',
  domain: 'weather',
  risk: 'read',
  external: false,
  reversible: true,
  input: {
    place: z.string().min(1).max(40).optional().describe('城市或区县，例如“杭州”“海淀区”'),
    days: z.number().int().min(1).max(7).optional().describe('看几天，默认 3'),
  },
  async run(args, ctx) {
    const scope = scopeOf(ctx);
    if (!enabledCapabilities(ctx.store, scope).has('weather')) {
      throw new HearthError(
        'capability_disabled',
        '主人没有开启“天气”。需要的话用 capability_request 申请',
        403,
      );
    }
    const profileCity = ctx.store.profile
      .all(ctx.householdId)
      .find((f) => /城市|所在地|住址|居住/.test(f.key))?.value;
    const place = args.place ?? profileCity;
    if (!place) return { text: '不知道家住在哪个城市。请问主人住在哪里（可以记到家庭档案里）。' };
    const loc = await geocode(place);
    if (!loc) return { text: `没找到“${place}”这个地方，换个说法试试（例如城市名）。` };
    const url =
      `https://api.open-meteo.com/v1/forecast?latitude=${loc.lat}&longitude=${loc.lon}&timezone=${encodeURIComponent(ctx.timezone)}` +
      `&forecast_days=${args.days ?? 3}&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max`;
    const res = await fetch(url, { signal: AbortSignal.timeout(10_000) });
    if (!res.ok) return { text: `天气服务暂时不可用（HTTP ${res.status}）。` };
    const j = (await res.json()) as { daily?: Daily };
    if (!j.daily) return { text: '天气服务没有返回数据。' };
    return {
      text: `${PRIVATE_DATA_MARKER}\n${describeForecast(loc.name, j.daily)}`,
      data: { place: loc.name },
    };
  },
});
