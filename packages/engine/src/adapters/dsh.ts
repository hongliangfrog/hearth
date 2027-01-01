import { spawn } from 'node:child_process';
import type { ChildProcess } from 'node:child_process';
import type { Logger } from '@hearth/core';
import { errorMessage } from '@hearth/core';
import type {
  AgentEngine,
  EngineCapabilities,
  EngineEvent,
  EngineTurn,
  ProvisioningCheck,
  ProvisioningReport,
} from '../types.js';
import { JsonRpcLineClient } from './jsonrpc-line.js';
import { isSessionRebuildMessage, nextBackoff } from '../supervisor-logic.js';

/*
 * DeepSeek Harness 适配器（docs/AGENT_RUNTIMES.md 第 3 章）。
 *
 * 对接官方 SDK 协议 dsh-sdk-protocol：Hearth 以子进程启动 `dsh --profile <profile>`，
 * 通过 stdio 上的换行分隔 JSON-RPC 驱动：
 *   initialize（一次）→ session/prompt（每轮）→ 收 session.event / session.status 通知 → shutdown。
 *
 * 智能体循环、工具调用、上下文压缩、子智能体全部由 dsh 完成；家庭工具由 dsh 的 MCP 客户端
 * 连接 Hearth MCP 获得（工具名形如 mcp__hearth__matter_create）。这里只做“翻译”。
 */

export interface DshEngineOptions {
  id: string;
  /** dsh 可执行文件，默认 `dsh`（PATH 中） */
  command: string;
  /** 启动的 profile，默认 sdk */
  profile: string;
  /** 额外的命令行参数（放在 --profile 之后） */
  args: string[];
  /** 工作目录（dsh 记录在会话头；也是其工作区根目录） */
  cwd: string;
  /** DSH_HOME；不设置时由 dsh 使用默认位置 */
  home?: string;
  /** initialize 的模型路由 */
  provider: string;
  model: string;
  reasoningEffort?: string;
  maxTokens?: number;
  /** 传给子进程的环境变量（值已解析）。其余环境变量不继承，避免泄露 Hearth 的密钥 */
  env: Record<string, string>;
  /** 单轮最长时间 */
  timeoutMs: number;
  logger: Logger;
  hearthMcpUrl: string;
  /** 测试注入：替代真实的子进程启动 */
  spawnProcess?: () => ChildProcess;
  /**
   * dsh 说“这个会话不存在”时上报（需求 2.3）：Hearth 据此清掉会话映射，
   * 下一轮带上自己存的历史重建，不会因为一条死映射把对话卡住。
   * 参数是 Hearth 的 conversationId（engine_session 行的稳定主键），不是 dsh 侧 key。
   */
  onSessionLost?: (conversationId: string) => void;
  /**
   * 会话重建（D1）：旧 dsh key 在引擎磁盘里已存在、无法再打开（取消重启后 create 撞
   * `already exists`），适配器换一个新的 dsh key 带历史重建，并通过本回调把新 key
   * 持久化到 (conversationId, engineId) 行，下一轮继续用它续接。
   */
  onSessionRebuilt?: (conversationId: string, newSessionId: string) => void;
}

/** dsh 会话事件中本适配器用到的部分（完整定义见 @deepseek-ai/dsh-session 的 SessionEventMap）。 */
interface DshSessionEvent {
  type: string;
  seq?: number;
  data?: {
    turn?: number;
    message?: {
      role?: string;
      content?: Array<{ type: string; text?: string }>;
      isError?: boolean;
    };
    callId?: string;
    name?: string;
    arguments?: string;
    reason?: { kind?: string; error?: { message?: string; code?: string } };
    interrupted?: boolean;
    usage?: { inputTokens?: number; outputTokens?: number; input?: number; output?: number };
    error?: { reason?: string };
  };
}

const EXPECTED_SERVER = 'deepseek-harness-sdk-runtime';
const INIT_TIMEOUT_MS = 30_000;
/** 系统默认环境中允许传给 dsh 的变量（运行所需，不含密钥） */
const PASSTHROUGH_ENV = ['PATH', 'HOME', 'LANG', 'LC_ALL', 'TZ', 'TMPDIR', 'NODE_OPTIONS'];

export class DshEngine implements AgentEngine {
  readonly id: string;
  private proc: ChildProcess | undefined;
  private client: JsonRpcLineClient | undefined;
  private ready: Promise<{ name: string; version: string }> | undefined;
  private stderrTail = '';
  /** 已在 dsh 中建立过的会话（首次进入时带上 Hearth 的历史） */
  private readonly knownSessions = new Set<string>();
  /** 同一 dsh 会话同时只跑一轮（协议不把回复归属到某次 prompt，只能按会话串行） */
  private readonly sessionLocks = new Map<string, Promise<void>>();
  /** 意外退出后待重拉的定时器（需求 2.1：按 1 秒 / 5 秒 / 30 秒退避） */
  private restartTimer: NodeJS.Timeout | undefined;
  /** 连续意外退出次数，只用来定退避档位，握手成功就归零 */
  private crashStreak = 0;

  constructor(private readonly options: DshEngineOptions) {
    this.id = options.id;
  }

  capabilities(): EngineCapabilities {
    return {
      streaming: true,
      toolEvents: true,
      cancel: false, // 协议没有单轮取消；Hearth 侧停止转发，必要时重启子进程
      backgroundTasks: true,
      nativeMemory: false,
      nativeSkills: true,
      multimodalInput: true,
      // dsh 自己把会话存在磁盘上（DSH_HOME），所以续接成立（需求 2.3）
      sessionResume: true,
    };
  }

  // -------------------------------------------------------------------------
  // 进程与握手
  // -------------------------------------------------------------------------

  private start(): Promise<{ name: string; version: string }> {
    if (this.ready && this.client && !this.client.isClosed) return this.ready;
    this.stop();
    const o = this.options;
    const proc = o.spawnProcess
      ? o.spawnProcess()
      : spawn(o.command, ['--profile', o.profile, ...o.args], {
          cwd: o.cwd,
          stdio: ['pipe', 'pipe', 'pipe'],
          env: this.childEnv(),
        });
    this.proc = proc;
    const stdout = proc.stdout;
    const stdin = proc.stdin;
    if (!stdout || !stdin) throw new Error('dsh 子进程没有可用的标准输入输出');
    proc.stderr?.setEncoding('utf8');
    proc.stderr?.on('data', (s: string) => {
      this.stderrTail = (this.stderrTail + s).slice(-4000);
    });
    const client = new JsonRpcLineClient(stdout, stdin);
    this.client = client;
    proc.on('exit', (code, signal) => {
      client.close(
        new Error(`dsh 已退出（code=${code ?? '-'} signal=${signal ?? '-'}）${this.tail()}`),
      );
      if (this.proc === proc) {
        this.proc = undefined;
        this.ready = undefined;
        this.knownSessions.clear();
        // 自己死的（不是 Hearth 主动关的）：按退避重拉，别让主人干等启动
        this.scheduleRestart();
      }
      o.logger.info({ engine: this.id, code, signal }, 'DeepSeek Harness 子进程已退出');
    });
    proc.on('error', (err) => client.close(err));

    this.ready = client
      .request<{ serverInfo: { name: string; version: string } }>(
        'initialize',
        {
          cwd: o.cwd,
          provider: o.provider,
          model: o.model,
          ...(o.reasoningEffort ? { reasoningEffort: o.reasoningEffort } : {}),
          ...(o.maxTokens ? { maxTokens: o.maxTokens } : {}),
        },
        INIT_TIMEOUT_MS,
      )
      .then((r) => {
        // 握手成功就说明引擎活着，累计的退避档位归零
        this.crashStreak = 0;
        return r.serverInfo;
      })
      .catch((err: unknown) => {
        this.stop();
        throw new Error(`DeepSeek Harness 握手失败：${errorMessage(err)}${this.tail()}`);
      });
    return this.ready;
  }

  /**
   * 子进程意外退出后按 1 秒 → 5 秒 → 30 秒退避重拉（需求 2.1），30 秒封顶。
   * 重拉走同一个 `start()`：主人这一轮要是先到了，就接上这次正在进行的握手，不会开两个进程。
   * 重拉失败不再自己无限重试：健康循环（`EngineSupervisor.checkHealth`）会按节拍再试一次。
   */
  private scheduleRestart(): void {
    if (this.restartTimer) return;
    const delay = nextBackoff(this.crashStreak + 1);
    this.crashStreak++;
    this.restartTimer = setTimeout(() => {
      this.restartTimer = undefined;
      if (this.client && !this.client.isClosed) return; // 已经被主人的这一轮拉起来了
      this.options.logger.info(
        { engine: this.id, delay, streak: this.crashStreak },
        '按退避重拉 DeepSeek Harness 子进程',
      );
      void this.start().catch((err: unknown) => {
        this.options.logger.warn(
          { engine: this.id, err: errorMessage(err) },
          'DeepSeek Harness 重拉未成功，本轮或健康检查会再试',
        );
      });
    }, delay);
    // 不能因为这个定时器让 hearthd 退不出去
    this.restartTimer.unref?.();
  }

  private childEnv(): NodeJS.ProcessEnv {
    const env: NodeJS.ProcessEnv = {};
    for (const k of PASSTHROUGH_ENV) if (process.env[k] !== undefined) env[k] = process.env[k];
    if (this.options.home) env['DSH_HOME'] = this.options.home;
    return { ...env, ...this.options.env };
  }

  private tail(): string {
    const t = this.stderrTail.trim();
    return t ? `\n${t.split('\n').slice(-5).join('\n')}` : '';
  }

  /** 关闭子进程（先请求 shutdown，再 SIGTERM）。主动关闭不重拉。 */
  stop(): void {
    if (this.restartTimer) {
      clearTimeout(this.restartTimer);
      this.restartTimer = undefined;
    }
    const proc = this.proc;
    const client = this.client;
    this.proc = undefined;
    this.client = undefined;
    this.ready = undefined;
    this.knownSessions.clear();
    if (!proc) return;
    void client
      ?.request('shutdown', undefined, 1000)
      .catch(() => undefined)
      .finally(() => {
        client.close();
        if (proc.exitCode === null) proc.kill('SIGTERM');
      });
  }

  async health(): Promise<{ ok: boolean; detail?: string }> {
    try {
      const info = await this.start();
      return { ok: true, detail: `${info.name} ${info.version}` };
    } catch (err) {
      return { ok: false, detail: errorMessage(err) };
    }
  }

  async verifyProvisioning(): Promise<ProvisioningReport> {
    const checks: ProvisioningCheck[] = [];
    try {
      const info = await this.start();
      checks.push({
        id: 'handshake',
        ok: info.name === EXPECTED_SERVER,
        detail:
          info.name === EXPECTED_SERVER
            ? `握手成功：${info.name} ${info.version}，模型 ${this.options.provider}/${this.options.model}`
            : `握手返回的服务名不是 ${EXPECTED_SERVER}：${info.name}`,
      });
    } catch (err) {
      checks.push({ id: 'handshake', ok: false, detail: errorMessage(err) });
    }
    checks.push({
      id: 'mcp',
      ok: null,
      detail: `请确认 dsh profile 的 cordis.patch.yml 中配置了 dsh-mcp-client（serverName: hearth，transport: streamable-http，url: ${this.options.hearthMcpUrl}，带引擎令牌），见 deploy/dsh/`,
    });
    checks.push({
      id: 'builtin_tools',
      ok: null,
      detail:
        '请确认 profile 关闭了终端 / 文件写入等高风险自带工具（或将沙箱设为只读），家庭事务只通过 Hearth 工具完成',
    });
    checks.push({
      id: 'model_route',
      ok: null,
      detail:
        this.options.provider === 'deepseek-official'
          ? '当前直接使用 DeepSeek 官方 API：对话内容与工具返回的家庭数据会发送到 DeepSeek。请确认主人已同意'
          : `模型路由：${this.options.provider}/${this.options.model}。若要数据不出家门，请让该 provider 指向 Hearth 模型网关`,
    });
    return { engineId: this.id, ok: checks.every((c) => c.ok !== false), checks };
  }

  // -------------------------------------------------------------------------
  // 对话
  // -------------------------------------------------------------------------

  async *send(turn: EngineTurn, signal: AbortSignal): AsyncGenerator<EngineEvent> {
    // 锁按 Hearth 会话串行；dsh 侧 key 可能因重建而变，不能拿它当锁键
    const conversationId = turn.conversationId;
    const previous = this.sessionLocks.get(conversationId) ?? Promise.resolve();
    let release!: () => void;
    const current = new Promise<void>((r) => (release = r));
    this.sessionLocks.set(
      conversationId,
      previous.then(() => current),
    );
    await previous;

    try {
      try {
        await this.start();
      } catch (err) {
        yield {
          type: 'error',
          code: 'engine_unavailable',
          message: errorMessage(err),
          retryable: true,
        };
        return;
      }
      const client = this.client;
      if (!client) {
        yield { type: 'error', code: 'engine_unavailable', message: 'dsh 未启动', retryable: true };
        return;
      }
      const resumed = turn.resumed === true;
      // 本轮用的 dsh 会话 key：优先用 Hearth 持久化的（可能是上次重建换的），首建时用 conversationId
      const dshKey = turn.engineSessionId || conversationId;
      const first = yield* this.runTurn(
        client,
        dshKey,
        this.promptText(turn, dshKey, resumed),
        resumed,
        signal,
      );
      if (first !== 'session_gone') return;
      // 续接不可用：会话真丢了，或取消重启后旧 key 在磁盘上撞 "already exists"。
      // 两种都用同一个稳定 key 重发都会再撞墙，所以必须换一个全新 dsh key，把 Hearth 存的历史带过去重建。
      const fresh = this.freshDshKey(conversationId);
      this.options.logger.info(
        { engine: this.id, conversationId, from: dshKey, to: fresh },
        'dsh 续接不可用，换新会话 key 带历史重建',
      );
      this.options.onSessionRebuilt?.(conversationId, fresh);
      const second = yield* this.runTurn(
        client,
        fresh,
        this.promptText(turn, fresh, false),
        false,
        signal,
      );
      if (second === 'session_gone') {
        // 连新 key 都建不起来（引擎整体不可用等）：清掉映射，下一轮从头重试
        this.options.onSessionLost?.(conversationId);
        yield {
          type: 'error',
          code: 'engine_session_gone',
          message: 'DeepSeek Harness 无法建立会话，请稍后再试',
          retryable: true,
        };
      }
    } finally {
      release();
      if (this.sessionLocks.get(conversationId) === current)
        this.sessionLocks.delete(conversationId);
    }
  }

  /**
   * 生成一个与任何历史 key 都不同的新 dsh 会话 key：以 conversationId 开头便于关联，
   * 后缀用时间戳 + 随机段防碰撞。这样 create 不会撞上磁盘上那个旧会话。
   */
  private freshDshKey(conversationId: string): string {
    const stamp = Date.now().toString(36);
    const rand = Math.random().toString(36).slice(2, 6);
    return `${conversationId}-r${stamp}${rand}`;
  }

  /**
   * 本轮发给 dsh 的文本：情境快照每轮都带；历史只在引擎那边没有这个会话时带。
   * resumed = Hearth 有会话映射（引擎自己带着历史），knownSessions = 本进程已经建过这个会话。
   */
  private promptText(turn: EngineTurn, sessionId: string, resumed: boolean): string {
    const parts: string[] = [];
    if (turn.context) parts.push(`<hearth-context>\n${turn.context}\n</hearth-context>`);
    if (!resumed && !this.knownSessions.has(sessionId) && turn.history.length > 0) {
      const lines = turn.history
        .slice(-20)
        .map((m) => `${m.role === 'user' ? '用户' : '助手'}：${m.content}`);
      parts.push(`<earlier-conversation>\n${lines.join('\n')}\n</earlier-conversation>`);
    }
    parts.push(turn.input);
    return parts.join('\n\n');
  }

  private async *runTurn(
    client: JsonRpcLineClient,
    sessionId: string,
    text: string,
    resumed: boolean,
    signal: AbortSignal,
  ): AsyncGenerator<EngineEvent, 'ok' | 'session_gone'> {
    const queue: EngineEvent[] = [];
    let wake: (() => void) | undefined;
    let finished = false;
    let started = false;
    let emittedText = false;
    const usage = { inputTokens: 0, outputTokens: 0 };
    const push = (e: EngineEvent) => {
      queue.push(e);
      wake?.();
    };
    const finish = (e?: EngineEvent) => {
      if (finished) return;
      if (e) queue.push(e);
      finished = true;
      wake?.();
    };

    const unsubscribe = client.onNotification((method, params) => {
      if (method === 'session.status') {
        const p = params as { sessionId?: string; status?: string };
        if (p.sessionId !== sessionId) return;
        if (p.status === 'running') started = true;
        // 只有在本轮已开始后才把 idle 视为结束（避免入队前的 idle 状态误判）
        if (p.status === 'idle' && started) finish({ type: 'done', usage: { ...usage } });
        return;
      }
      if (method !== 'session.event') return;
      const p = params as { sessionId?: string; event?: DshSessionEvent };
      if (p.sessionId !== sessionId || !p.event) return;
      const ev = p.event;
      const d = ev.data ?? {};
      switch (ev.type) {
        case 'turn/start':
          started = true;
          break;
        case 'assistant/message': {
          const t = (d.message?.content ?? [])
            .filter((b) => b.type === 'text' && b.text)
            .map((b) => b.text)
            .join('');
          if (t) {
            // 同一轮多个步骤的文本之间换行分隔
            push({ type: 'text', delta: emittedText ? `\n\n${t}` : t });
            emittedText = true;
          }
          usage.inputTokens += d.usage?.inputTokens ?? d.usage?.input ?? 0;
          usage.outputTokens += d.usage?.outputTokens ?? d.usage?.output ?? 0;
          break;
        }
        case 'tool/call':
          if (d.callId && d.name) {
            let args: unknown;
            try {
              args = d.arguments ? JSON.parse(d.arguments) : undefined;
            } catch {
              args = undefined;
            }
            push({ type: 'tool_call', id: d.callId, name: stripMcpPrefix(d.name), args });
          }
          break;
        case 'tool/result': {
          const callId = (d.message as { toolCallId?: string } | undefined)?.toolCallId;
          if (callId) {
            push({
              type: 'tool_result',
              id: callId,
              ok: d.message?.isError !== true,
              summary: d.error?.reason,
            });
          }
          break;
        }
        case 'turn/end': {
          const kind = d.reason?.kind;
          if (kind === 'error') {
            finish({
              type: 'error',
              code: d.reason?.error?.code ?? 'engine_error',
              message: d.reason?.error?.message ?? 'DeepSeek Harness 执行失败',
              retryable: true,
            });
          } else if (kind === 'aborted') {
            finish({ type: 'error', code: 'cancelled', message: '已停止', retryable: true });
          }
          // completed / max-tokens：等 session.status idle（同一次激活可能还有后续步骤）
          break;
        }
      }
    });

    const timer = setTimeout(
      () =>
        finish({
          type: 'error',
          code: 'engine_timeout',
          message: `DeepSeek Harness 超过 ${Math.round(this.options.timeoutMs / 1000)} 秒没有完成`,
          retryable: true,
        }),
      this.options.timeoutMs,
    );
    const onAbort = () => finish();
    signal.addEventListener('abort', onAbort);

    // 子进程崩溃 / stdout 结束：立刻结束本轮并交回控制权，不要干等到超时
    const unsubscribeClose = client.onClose((err) =>
      finish({
        type: 'error',
        code: 'engine_unavailable',
        message: errorMessage(err),
        retryable: true,
      }),
    );

    try {
      try {
        await client.request('session/prompt', {
          sessionId,
          contentBlocks: [{ type: 'text', text }],
        });
        this.knownSessions.add(sessionId);
      } catch (err) {
        const message = errorMessage(err);
        // 续接时会话不可用（不存在或重启后已存在）：交回 send() 清映射重放，这条错误先压住不发给主人
        if (isSessionRebuildMessage(message)) {
          // 记录 dsh 原始错误串，便于区分「会话不存在」与「重启后已存在」两类，据此定重建策略
          this.options.logger.info(
            { engine: this.id, sessionId, resumed, detail: message.slice(0, 300) },
            'dsh session/prompt 判定为需重建',
          );
          return 'session_gone';
        }
        finish({
          type: 'error',
          code: 'engine_error',
          message,
          retryable: true,
        });
      }
      while (true) {
        while (queue.length) {
          const e = queue.shift();
          if (e) yield e;
        }
        if (finished) break;
        await new Promise<void>((r) => (wake = r));
        wake = undefined;
      }
      return 'ok';
    } finally {
      clearTimeout(timer);
      signal.removeEventListener('abort', onAbort);
      unsubscribe();
      unsubscribeClose();
      // 取消：协议不支持单轮取消，重启子进程，避免旧的一轮继续占用会话、继续调用工具
      if (signal.aborted) {
        this.options.logger.info({ engine: this.id }, '取消本轮：重启 dsh 子进程');
        this.stop();
      }
    }
  }
}

/** mcp__hearth__matter_create → matter_create（与 Hermes 的工具名保持一致，前端据此显示工具说明）。 */
export function stripMcpPrefix(name: string): string {
  if (!name.startsWith('mcp__')) return name;
  const rest = name.slice(5);
  const i = rest.indexOf('__');
  return i > 0 ? rest.slice(i + 2) : name;
}
