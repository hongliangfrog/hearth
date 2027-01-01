import { describe, expect, it } from 'vitest';
import { buildGuardianPrompt, parseVerdict } from '../src/guardian.js';
import { personaPrompt } from '@hearth/engine';

describe('守门员', () => {
  it('解析结果：容忍前后文字；解析不了按不放行', () => {
    expect(parseVerdict('结论：{"ok": true, "reason": "符合存钱目标"}')).toEqual({
      ok: true,
      reason: '符合存钱目标',
    });
    expect(parseVerdict('{"ok": false}')).toEqual({ ok: false, reason: '需要主人确认' });
    expect(parseVerdict('看起来没问题').ok).toBe(false);
    expect(parseVerdict('{"ok": "yes"}').ok).toBe(false);
  });

  it('复核提示包含成员、目标、规矩和参数，不包含触发它的外部内容', () => {
    const p = buildGuardianPrompt({
      tool: 'family_remind',
      title: '提醒家人',
      description: '给家人建提醒',
      args: { who: '老婆', title: '交物业费' },
      goals: [{ title: '不错过任何缴费', tier: 'focus' }],
      rules: ['物业费每季度初交'],
      members: ['我', '老婆'],
    });
    expect(p).toContain('老婆');
    expect(p).toContain('不错过任何缴费');
    expect(p).toContain('物业费每季度初交');
    expect(p).toContain('交物业费');
    expect(p.startsWith('[hearth:private]')).toBe(true);
  });
});

describe('人设', () => {
  it('替换名字并加上风格说明', () => {
    const base = '你是这个家庭的 AI 管家“Hearth”，替主人打理事务。';
    const t = personaPrompt(base, { name: '阿福', style: 'warm', extra: '叫我老板' });
    expect(t).toContain('“阿福”');
    expect(t).not.toContain('“Hearth”');
    expect(t).toContain('温暖体贴');
    expect(t).toContain('叫我老板');
    expect(personaPrompt(base, undefined)).toBe(base);
  });
});
