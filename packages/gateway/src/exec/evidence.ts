import type { EvidenceKind } from '@hearth/store';

/*
 * 回执校验（EVOLUTION_DESIGN §4.7）。每类动作预先定义“成功证据”，拿不到就是“未确认”。
 * 这里只有纯判定：怎么取证（下发 calendar.free_busy / sms.search / screen.read）由 ExecService 调设备工具。
 */
export interface EvidenceResult {
  ok: boolean;
  text: string;
}

const has = (hay: string, needle: string | null | undefined): boolean =>
  !!needle && hay.replace(/\s+/g, '').includes(needle.replace(/\s+/g, ''));

/** 成功字样（屏幕读取用）。 */
const SUCCESS_WORDS = ['支付成功', '缴费成功', '已提交', '提交成功', '预约成功', '操作成功', '已完成', '已缴费'];

/**
 * @param kind 证据种类
 * @param arg  期望出现的关键字（日历标题、短信内容片段、屏幕关键字）
 * @param observed 取证得到的原文（设备能力返回的文字、对方回复等）
 */
export function judgeEvidence(kind: EvidenceKind, arg: string | null, observed: string | null): EvidenceResult {
  switch (kind) {
    case 'calendar_written':
      return has(observed ?? '', arg)
        ? { ok: true, text: '日历里已查到这条安排' }
        : { ok: false, text: '日历里没有查到这条安排' };
    case 'alarm_set':
      // 手机自报：没有第三方可核对，如实标注
      return observed && /已设|成功|ok/i.test(observed)
        ? { ok: true, text: '手机回报闹钟已设置（手机自报）' }
        : { ok: false, text: '手机没有确认闹钟设置' };
    case 'sms_sent':
      return has(observed ?? '', arg)
        ? { ok: true, text: '已发送箱里找到这条短信' }
        : { ok: false, text: '已发送箱里没有找到这条短信' };
    case 'screen_text': {
      const hit = SUCCESS_WORDS.find((w) => has(observed ?? '', w)) ?? (has(observed ?? '', arg) ? arg : null);
      return hit ? { ok: true, text: `屏幕上出现“${hit}”` } : { ok: false, text: '屏幕上没有看到成功的提示' };
    }
    case 'reply_received':
      return has(observed ?? '', arg)
        ? { ok: true, text: '对方已回复' }
        : { ok: false, text: '还没有收到对方的回复' };
    case 'owner_confirm':
      return observed === 'confirmed'
        ? { ok: true, text: '主人确认已办好' }
        : { ok: false, text: '等主人确认' };
  }
}

/** 默认等待证据的时长（毫秒）：等对方回复 72 小时，其余 10 分钟。 */
export function defaultWaitMs(kind: EvidenceKind): number {
  return kind === 'reply_received' || kind === 'owner_confirm' ? 72 * 3_600_000 : 10 * 60_000;
}
