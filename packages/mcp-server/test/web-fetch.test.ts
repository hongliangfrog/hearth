/**
 * 网页查询的地址闸门（SSRF 防护，docs/BENCHMARK_MUSE.md M5）：
 * 只用 IP 字面量与保留域名做断言，不联网、不走 DNS 解析。
 */
import { describe, expect, it } from 'vitest';
import { HearthError } from '@hearth/core';
import { assertPublic, htmlToText, isPrivateAddress } from '../src/tools/web.js';

describe('isPrivateAddress：IPv4 全表', () => {
  const denied = [
    '0.0.0.0',
    '10.0.0.0',
    '10.255.255.255',
    '127.0.0.1',
    '127.1.2.3',
    '169.254.1.1',
    '169.254.169.254',
    '172.16.0.1',
    '172.31.255.255',
    '192.168.1.20',
    // CGNAT / Tailscale
    '100.64.0.1',
    '100.100.1.1',
    '100.127.255.255',
    // 组播与保留
    '224.0.0.1',
    '239.1.1.1',
    '255.255.255.255',
  ];
  for (const ip of denied) {
    it(`拒绝 ${ip}`, () => {
      expect(isPrivateAddress(ip)).toBe(true);
    });
  }

  const allowed = [
    '1.1.1.1',
    '8.8.8.8',
    '9.255.255.255',
    '128.0.0.1',
    '169.253.1.1',
    '169.255.1.1',
    '172.15.0.1',
    '172.32.0.1',
    '192.167.1.1',
    '192.169.1.1',
    '100.63.255.255',
    '100.128.0.1',
    '223.255.255.255',
    '2400:3200::1',
  ];
  for (const ip of allowed) {
    it(`放行 ${ip}`, () => {
      expect(isPrivateAddress(ip)).toBe(false);
    });
  }
});

describe('isPrivateAddress：IPv6 与 IPv4 映射', () => {
  for (const ip of ['::', '::1', 'fc00::', 'fd12:3456::1', 'fe80::1', 'ff02::1']) {
    it(`拒绝 ${ip}`, () => {
      expect(isPrivateAddress(ip)).toBe(true);
    });
  }

  for (const ip of ['::ffff:127.0.0.1', '::ffff:192.168.1.1', '::FFFF:10.1.2.3']) {
    it(`映射到 v4 的也拒绝：${ip}`, () => {
      expect(isPrivateAddress(ip)).toBe(true);
    });
  }

  it('映射到公网 v4 的放行', () => {
    expect(isPrivateAddress('::ffff:8.8.8.8')).toBe(false);
  });

  it('公网 v6 放行', () => {
    expect(isPrivateAddress('2001:4860:4860::8888')).toBe(false);
  });

  it('域名不在这个函数里判断（交给 assertPublic 的名单与解析）', () => {
    expect(isPrivateAddress('example.com')).toBe(false);
    expect(isPrivateAddress('')).toBe(false);
  });
});

describe('assertPublic：只放行 http(s) 到公网', () => {
  const denied: Array<[string, string]> = [
    ['file:///etc/passwd', 'bad_url'],
    ['ftp://8.8.8.8/', 'bad_url'],
    ['http://user:pw@8.8.8.8/', 'bad_url'],
    ['http://admin@8.8.8.8/', 'bad_url'],
    ['http://localhost:8080/', 'private_url'],
    ['http://LOCALHOST/', 'private_url'],
    ['http://nas.local/', 'private_url'],
    ['http://printer.internal/', 'private_url'],
    ['http://abc123.ts.net/', 'private_url'],
    ['http://127.0.0.1:19999/api/v1/health', 'private_url'],
    ['http://0.0.0.0/', 'private_url'],
    ['https://192.168.1.20/', 'private_url'],
    ['https://172.16.0.1/', 'private_url'],
    ['http://169.254.169.254/latest/meta-data/', 'private_url'],
    ['http://100.64.1.1/', 'private_url'],
    ['http://[::1]/', 'private_url'],
    ['http://[fd00::1]/', 'private_url'],
    ['http://[fe80::1]/', 'private_url'],
  ];
  for (const [href, code] of denied) {
    it(`拒绝 ${href}`, async () => {
      await expect(assertPublic(new URL(href))).rejects.toMatchObject({
        code,
        name: 'HearthError',
      });
    });
  }

  const allowed = [
    'http://8.8.8.8/',
    'https://223.5.5.5/a?b=1',
    'http://[2400:3200::1]/',
    'https://93.184.216.34/',
  ];
  for (const href of allowed) {
    it(`放行 ${href}（IP 字面量不查 DNS）`, async () => {
      await expect(assertPublic(new URL(href))).resolves.toBeUndefined();
    });
  }

  it('带 zone id 的链路本地地址（fe80::1%eth0）根本构造不出 URL', () => {
    // WHATWG 解析器不受理 IPv6 zone：这类地址在 new URL() 就被拒，进不到 assertPublic。
    // 记在这里是为了以后改 assertPublic 时能看见：防线是“进不来”，不是“进来了被返 403”。
    expect(() => new URL('http://[fe80::1%25eth0]/')).toThrow(TypeError);
  });

  it('错误码与 HTTP 状态：坏网址 400，内网地址 403', async () => {
    await expect(assertPublic(new URL('file:///etc/passwd'))).rejects.toMatchObject({
      status: 400,
    });
    await expect(assertPublic(new URL('http://192.168.1.1/'))).rejects.toMatchObject({
      status: 403,
    });
  });

  it('抛出的是 HearthError（路由靠 code 给用户看得懂的文案）', async () => {
    const err = await assertPublic(new URL('http://localhost/')).catch((e: unknown) => e);
    expect(err).toBeInstanceOf(HearthError);
    expect((err as HearthError).code).toBe('private_url');
    expect((err as HearthError).message).toContain('家里');
  });
});

describe('htmlToText：外部内容只留正文', () => {
  const page =
    '<html><head><title>通知 &amp; 公告</title><script>alert(1)</script><style>p{color:red}</style></head>' +
    '<body><nav><a href="/">首页</a></nav><header>站点抬头</header>' +
    '<p>第一段</p><p>第二段&nbsp;内容</p><footer>版权所有</footer>' +
    '<iframe src="http://127.0.0.1"></iframe></body></html>';

  it('标题取出来并解码实体', () => {
    expect(htmlToText(page).title).toBe('通知 & 公告');
  });

  it('脚本、样式、导航、抬头、页脚、iframe 都不留', () => {
    const { text } = htmlToText(page);
    expect(text).toContain('第一段');
    expect(text).toContain('第二段 内容');
    for (const gone of ['alert', 'color:red', '首页', '站点抬头', '版权所有', '127.0.0.1'])
      expect(text).not.toContain(gone);
  });

  it('没有 title 标签时给空串，不给 undefined', () => {
    expect(htmlToText('<p>只有正文</p>')).toEqual({ title: '', text: '只有正文' });
  });

  it('块结束与 <br> 换成换行，行内标签换成空格', () => {
    const { text } = htmlToText(
      '<div>第一行<br>第二行</div><ul><li>甲</li><li>乙</li></ul><p>丙<span>丁</span></p>',
    );
    expect(text.split('\n').map((s) => s.trim())).toEqual([
      '第一行',
      '第二行',
      '甲',
      '乙',
      '丙 丁',
    ]);
  });

  it('实体按网页原样还原', () => {
    const { text } = htmlToText('<p>a &amp; b &lt; c &gt; d &quot;e&quot; &#39;f&#39; &nbsp;g</p>');
    expect(text).toBe('a & b < c > d "e" \'f\' g');
  });

  it('连续空白压成一个空格，首尾去掉', () => {
    expect(htmlToText('<p>   很多      空白\n\t换行   </p>  ')).toEqual({
      title: '',
      text: '很多 空白 换行',
    });
  });

  it('标签属性里带 > 时整个标签一起消失（安全边界是 assertPublic，这里只管不给漏半截 markup）', () => {
    expect(htmlToText('<p title="a>b">正文</p>').text).toBe('正文');
  });
});
