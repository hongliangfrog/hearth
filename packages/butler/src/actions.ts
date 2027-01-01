import type { NudgeAction } from '@hearth/store';

/*
 * 手机端可执行的动作（docs/NEXT_ITERATION.md 5.1）。服务端只描述“做什么”，由手机端按 type 渲染并执行。
 * 新增动作类型：在这里加一个构造函数，再在安卓 core:ui 的 ActionRegistry 注册一次。
 */

export const Action = {
  /** 复制文本（取件码、户号） */
  copy: (label: string, text: string): NudgeAction => ({ type: 'copy', label, text }),
  /** 地图导航到某地 */
  navigate: (label: string, query: string): NudgeAction => ({ type: 'navigate', label, query }),
  /** 写入系统日历 */
  calendar: (
    label: string,
    title: string,
    start: string,
    end?: string,
    location?: string,
    notes?: string,
  ): NudgeAction => ({
    type: 'calendar',
    label,
    title,
    start,
    ...(end ? { end } : {}),
    ...(location ? { location } : {}),
    ...(notes ? { notes } : {}),
  }),
  /** 设系统闹钟（本地时间） */
  alarm: (label: string, at: string, message: string): NudgeAction => ({
    type: 'alarm',
    label,
    at,
    message,
  }),
  /** 打开某个 App（按包名，打不开时退回应用商店搜索） */
  openApp: (label: string, packageName: string, fallbackQuery: string): NudgeAction => ({
    type: 'open_app',
    label,
    packageName,
    fallbackQuery,
  }),
  /** 拨号（只预填，由用户拨出） */
  dial: (label: string, number: string): NudgeAction => ({ type: 'dial', label, number }),
  /** 把事务标记为完成 */
  done: (label: string, matterId: string): NudgeAction => ({
    type: 'matter_done',
    label,
    matterId,
  }),
  /** 进入对话继续处理（预填内容） */
  ask: (label: string, prompt: string): NudgeAction => ({ type: 'ask', label, prompt }),
};

/** 常见发卡行 / 平台的 App 包名，用于“打开 App 还款”。 */
export const ISSUER_APPS: Record<string, string> = {
  招商银行: 'cmb.pb',
  招行: 'cmb.pb',
  工商银行: 'com.icbc',
  工行: 'com.icbc',
  建设银行: 'com.chinamworld.main',
  建行: 'com.chinamworld.main',
  农业银行: 'com.android.bankabc',
  农行: 'com.android.bankabc',
  中国银行: 'com.chinamworld.bocmbci',
  交通银行: 'com.bankcomm.Bankcomm',
  交行: 'com.bankcomm.Bankcomm',
  浦发银行: 'cn.com.spdb.mobilebank.per',
  中信银行: 'com.ecitic.bank.mobile',
  光大银行: 'com.cebbank.mobile.cemb',
  民生银行: 'cn.com.cmbc.newmbank',
  兴业银行: 'com.cib.cibmb',
  平安银行: 'com.pingan.paces.ccms',
  广发银行: 'com.cgbchina.xpt',
  花呗: 'com.eg.android.AlipayGphone',
  借呗: 'com.eg.android.AlipayGphone',
  白条: 'com.jingdong.app.mall',
};

export const APP_12306 = 'com.MobileTicket';
