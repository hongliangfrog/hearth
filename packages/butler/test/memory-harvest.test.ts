import { describe, expect, it } from 'vitest';
import { harvestMemories } from '../src/index.js';

const contents = (t: string) => harvestMemories(t).map((c) => c.content);

describe('自动记忆提炼', () => {
  it('过敏、忌口、偏好', () => {
    expect(contents('对了，我老婆对芒果过敏，别推荐芒果味的')).toEqual(['老婆对芒果过敏']);
    expect(contents('儿子不吃香菜')).toEqual(['儿子不吃香菜']);
    expect(contents('我妈最喜欢越剧')).toEqual(['妈对越剧喜欢'.replace('对越剧喜欢', '喜欢越剧')]);
  });

  it('生日、学校、慢病、车牌', () => {
    expect(contents('女儿生日是3月8号')).toEqual(['女儿的生日是3月8日']);
    expect(contents('儿子在文三路小学读五年级')).toEqual(['儿子在文三路小学读五年级']);
    expect(contents('我爸有高血压')).toEqual(['爸有高血压']);
    expect(contents('我的车牌号是浙A12345')).toEqual(['家里的车牌号是浙A12345']);
  });

  it('“帮我记住”：没有更具体的规则时整句作为候选', () => {
    expect(contents('帮我记住：物业电话 88886666。')).toEqual(['物业电话 88886666']);
    // 已被具体规则识别时不重复
    expect(contents('记住，我老婆对花粉过敏')).toEqual(['老婆对花粉过敏']);
  });

  it('绝不提炼验证码、密码、证件号、银行卡号', () => {
    expect(contents('记住我的银行卡密码是 123456')).toEqual([]);
    expect(contents('记一下验证码 482913')).toEqual([]);
    expect(contents('帮我记住身份证 330102199001011234')).toEqual([]);
    expect(contents('记住卡号 6222021234567890123')).toEqual([]);
  });

  it('普通对话不产生候选', () => {
    expect(contents('今天天气怎么样')).toEqual([]);
    expect(contents('这周钱花哪了')).toEqual([]);
  });
});
