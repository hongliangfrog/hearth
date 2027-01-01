import type { SearchHit } from './tool.js';

/*
 * 网络搜索提供方（需求 9.1）：可插拔。
 * - searxng：自托管 SearXNG 的 JSON 接口（GET {baseUrl}/search?q=&format=json），需要在 SearXNG 设置里开启 json 格式；
 * - tavily：Tavily Search API（POST https://api.tavily.com/search）。
 * 只发查询词，不带任何主人凭据；结果截断后交给工具层包成“资料”。
 */

export type SearchConfig =
  | { provider: 'searxng'; baseUrl: string; language?: string }
  | { provider: 'tavily'; apiKey: string; baseUrl?: string };

const TIMEOUT_MS = 12_000;

export function createSearchProvider(
  cfg: SearchConfig,
  fetchImpl: typeof fetch = fetch,
): (query: string, k: number) => Promise<SearchHit[]> {
  if (cfg.provider === 'searxng') {
    return async (query, k) => {
      const url = new URL('/search', cfg.baseUrl);
      url.searchParams.set('q', query);
      url.searchParams.set('format', 'json');
      url.searchParams.set('language', cfg.language ?? 'zh-CN');
      url.searchParams.set('safesearch', '1');
      const res = await fetchImpl(url, { signal: AbortSignal.timeout(TIMEOUT_MS) });
      if (!res.ok) throw new Error(`搜索服务返回 HTTP ${res.status}`);
      const body = (await res.json()) as { results?: Array<{ title?: string; url?: string; content?: string }> };
      return normalize(body.results ?? [], k, (r) => ({ title: r.title, url: r.url, snippet: r.content }));
    };
  }
  return async (query, k) => {
    const res = await fetchImpl(new URL('/search', cfg.baseUrl ?? 'https://api.tavily.com'), {
      method: 'POST',
      headers: { 'content-type': 'application/json', authorization: `Bearer ${cfg.apiKey}` },
      body: JSON.stringify({ query, max_results: k, search_depth: 'basic' }),
      signal: AbortSignal.timeout(TIMEOUT_MS),
    });
    if (!res.ok) throw new Error(`搜索服务返回 HTTP ${res.status}`);
    const body = (await res.json()) as { results?: Array<{ title?: string; url?: string; content?: string }> };
    return normalize(body.results ?? [], k, (r) => ({ title: r.title, url: r.url, snippet: r.content }));
  };
}

function normalize<T>(
  rows: T[],
  k: number,
  pick: (r: T) => { title?: string; url?: string; snippet?: string },
): SearchHit[] {
  const seen = new Set<string>();
  const out: SearchHit[] = [];
  for (const r of rows) {
    const p = pick(r);
    if (!p.url || !/^https?:\/\//.test(p.url) || seen.has(p.url)) continue;
    seen.add(p.url);
    out.push({
      title: (p.title ?? p.url).slice(0, 120),
      url: p.url,
      snippet: (p.snippet ?? '').replace(/\s+/g, ' ').slice(0, 400),
    });
    if (out.length >= k) break;
  }
  return out;
}
