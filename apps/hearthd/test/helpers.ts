import { createServer } from 'node:http';
import type { IncomingMessage, Server, ServerResponse } from 'node:http';
import type { AddressInfo } from 'node:net';
import { resolve } from 'node:path';
import { createLogger, hearthConfigSchema, modelsConfigSchema } from '@hearth/core';
import type { LoadedConfig } from '@hearth/core';
import { buildApp } from '@hearth/gateway';
import type { AppContext } from '@hearth/gateway';
import type { ModelRegistry } from '@hearth/model-gateway';
import { createStore, openDatabase } from '@hearth/store';
import type { FastifyInstance } from 'fastify';
import { createServices } from '../src/bootstrap.js';
import type { Runtime } from '../src/bootstrap.js';

export interface FakeUpstream {
  url: string;
  requests: Array<{ body: Record<string, unknown>; authorization: string | undefined }>;
  /** 设置为 false 模拟上游宕机（返回 503） */
  up: boolean;
  /** 对话接口返回的 HTTP 状态码（模拟余额不足 402 等） */
  status: number;
  close(): Promise<void>;
}

/** 假的 OpenAI 兼容模型服务：记录收到的请求，返回固定回复。 */
export async function startFakeUpstream(reply: string): Promise<FakeUpstream> {
  const state: FakeUpstream = {
    url: '',
    requests: [],
    up: true,
    status: 200,
    close: async () => undefined,
  };
  const server: Server = createServer((req: IncomingMessage, res: ServerResponse) => {
    let raw = '';
    req.on('data', (c: Buffer) => (raw += c.toString()));
    req.on('end', () => {
      if (!state.up) {
        res.writeHead(503).end('down');
        return;
      }
      if (req.url?.endsWith('/models')) {
        res
          .writeHead(200, { 'content-type': 'application/json' })
          .end('{"object":"list","data":[]}');
        return;
      }
      const body = JSON.parse(raw || '{}') as Record<string, unknown>;
      state.requests.push({ body, authorization: req.headers.authorization });
      if (state.status !== 200) {
        res
          .writeHead(state.status, { 'content-type': 'application/json' })
          .end('{"error":{"message":"Insufficient Balance"}}');
        return;
      }
      if (body['stream'] === true) {
        res.writeHead(200, { 'content-type': 'text/event-stream' });
        res.write(`data: ${JSON.stringify({ choices: [{ delta: { content: reply } }] })}\n\n`);
        res.write(
          `data: ${JSON.stringify({ choices: [], usage: { prompt_tokens: 10, completion_tokens: 5 } })}\n\n`,
        );
        res.end('data: [DONE]\n\n');
        return;
      }
      res.writeHead(200, { 'content-type': 'application/json' }).end(
        JSON.stringify({
          choices: [
            { index: 0, message: { role: 'assistant', content: reply }, finish_reason: 'stop' },
          ],
          usage: { prompt_tokens: 10, completion_tokens: 5 },
        }),
      );
    });
  });
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address() as AddressInfo;
  state.url = `http://127.0.0.1:${port}/v1`;
  state.close = () => new Promise((resolve) => server.close(() => resolve()));
  return state;
}

export interface TestApp {
  app: FastifyInstance;
  rt: Runtime;
  ctx: AppContext;
  models: ModelRegistry;
  householdId: string;
  ownerId: string;
  engineToken: string;
  deviceToken: string;
  close(): Promise<void>;
}

/** 在进程内启动完整的 Hearth（内存数据库），模型来源指向假上游。 */
export async function startHearth(opts: {
  home: FakeUpstream;
  cloud: FakeUpstream;
  privacy?: {
    defaultUserSensitivity?: 'public' | 'private';
    systemMessages?: 'private' | 'inspect';
  };
  /** 运行位置：默认 home；测 /healthz 在手机上的额外字段时传 'phone' */
  runtimeKind?: 'home' | 'phone';
}): Promise<TestApp> {
  const hearth = hearthConfigSchema.parse({
    household: { name: '测试之家', ownerName: '测试者', timezone: 'Asia/Shanghai' },
    ...(opts.runtimeKind ? { runtime: { kind: opts.runtimeKind } } : {}),
    engines: {
      default: 'fake',
      providers: {
        fake: {
          kind: 'openai_compatible',
          baseUrl: opts.home.url,
          model: 'engine-model',
          apiKeyRef: 'env:FAKE_ENGINE_KEY',
        },
      },
    },
    privacy: opts.privacy ?? {},
  });
  const models = modelsConfigSchema.parse({
    providers: [
      { id: 'home', kind: 'openai_compatible', baseUrl: opts.home.url, zone: 'home' },
      {
        id: 'cloud',
        kind: 'openai_compatible',
        baseUrl: opts.cloud.url,
        zone: 'cloud',
        concurrency: 4,
      },
    ],
    models: [
      { id: 'local', provider: 'home', name: 'local-model', caps: { tools: true } },
      { id: 'remote', provider: 'cloud', name: 'cloud-model', caps: { tools: true } },
    ],
    aliases: {
      'hearth-auto': { prefer: ['remote', 'local'] }, // 故意把云端放前面，验证信任区过滤
      'hearth-local': { prefer: ['local'] },
    },
  });
  // 指向仓库 config 目录：未配置 goals.yaml 时回退到 goals.example.yaml
  const configDir = resolve(import.meta.dirname, '../../../config');
  const loaded: LoadedConfig = { hearth, models, dataDir: ':memory:', configDir };
  const db = openDatabase(':memory:');
  const store = createStore(db, 'test-secret-test-secret-test-secret-00');
  const { household, owner } = store.households.ensure({
    name: '测试之家',
    timezone: 'Asia/Shanghai',
    ownerName: '测试者',
  });
  const rt: Runtime = {
    loaded,
    store,
    logger: createLogger({ level: 'silent' }),
    close: () => db.close(),
  };
  const { ctx } = createServices(rt);
  const app = buildApp(ctx);
  await app.ready();

  const engineToken = store.tokens.issue({
    kind: 'engine',
    householdId: household.id,
    memberId: owner.id,
    engineId: 'fake',
    label: 'test-engine',
    scopes: ['mcp', 'llm'],
  }).token;
  const deviceToken = store.tokens.issue({
    kind: 'device',
    householdId: household.id,
    memberId: owner.id,
    label: 'test-device',
    scopes: ['api'],
  }).token;

  return {
    app,
    rt,
    ctx,
    models: ctx.models,
    householdId: household.id,
    ownerId: owner.id,
    engineToken,
    deviceToken,
    close: async () => {
      ctx.tasks.stopAll();
      await ctx.tasks.drain();
      await app.close();
      rt.close();
    },
  };
}

/** 调用 MCP 工具（无状态 Streamable HTTP：一次 POST 完成 initialize 之外的调用）。 */
export async function mcpCall(
  t: TestApp,
  method: string,
  params: Record<string, unknown>,
): Promise<{ status: number; json: Record<string, unknown> | undefined }> {
  const res = await t.app.inject({
    method: 'POST',
    url: '/mcp',
    headers: {
      authorization: `Bearer ${t.engineToken}`,
      'content-type': 'application/json',
      accept: 'application/json, text/event-stream',
    },
    payload: { jsonrpc: '2.0', id: 1, method, params },
  });
  const text = res.body;
  // 响应可能是 JSON 或 SSE（取最后一个 data 行）
  const dataLine = text
    .split('\n')
    .filter((l) => l.startsWith('data:'))
    .pop();
  const raw = dataLine ? dataLine.slice(5).trim() : text;
  return {
    status: res.statusCode,
    json: raw ? (JSON.parse(raw) as Record<string, unknown>) : undefined,
  };
}

export function toolText(json: Record<string, unknown> | undefined): string {
  const result = json?.['result'] as { content?: Array<{ text?: string }> } | undefined;
  return result?.content?.map((c) => c.text ?? '').join('\n') ?? JSON.stringify(json);
}
