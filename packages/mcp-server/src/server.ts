import { createHash } from 'node:crypto';
import { McpServer } from '@modelcontextprotocol/sdk/server/mcp.js';
import type { CallToolResult } from '@modelcontextprotocol/sdk/types.js';
import type { CallerIdentity, ToolExecutor } from './executor.js';
import type { ToolDef } from './tool.js';

const INSTRUCTIONS = [
  'Hearth 是这个家庭的事务管家，数据保存在家里。',
  '- 涉及用户个人情况、家人、偏好的问题，先用 memory_search 检索，再回答；',
  '- 用户提到以后用得上的稳定信息时，用 memory_save 记下来；',
  '- 需要按时处理的事，用 reminder_create 建提醒，时间用家庭时区的本地时间；',
  '- 用户提到需要跟进到办完的事（有截止日期的缴费、续保、报名、采购），用 matter_create 交给管家跟进，比单次提醒更可靠；',
  '- 回答“最近有什么事 / 今天要做什么 / 这周怎么样”前，先用 butler_briefing 看简报；问钱花在哪，用 finance_query；',
  '- 用户说某件事办完了，用 matter_update 标记完成；聊到目标的进展（成绩、存款、运动），用 goal_log 记下来；',
  '- 工具返回“需要用户确认”时，如实转告用户，不要重复调用；',
  '- 不要把密码、验证码、完整证件号或银行卡号写进记忆或提醒。',
].join('\n');

/** 参数指纹（键排序后取哈希），用于幂等键。导出供测试。 */
export function fingerprint(args: unknown): string {
  const canon = (v: unknown): unknown =>
    Array.isArray(v)
      ? v.map(canon)
      : v && typeof v === 'object'
        ? Object.fromEntries(
            Object.entries(v as Record<string, unknown>)
              .sort(([a], [b]) => a.localeCompare(b))
              .map(([k, x]) => [k, canon(x)]),
          )
        : v;
  return createHash('sha1').update(JSON.stringify(canon(args ?? {}))).digest('hex').slice(0, 16);
}

/**
 * 为一次 MCP 会话创建 Server。身份在会话建立时由访问令牌确定，
 * 同一会话内的所有工具调用都以该身份执行。
 */
export function createMcpServer(
  executor: ToolExecutor,
  caller: CallerIdentity,
  /** 只暴露其中的工具（例如手机端智能体只能用主人授权范围内的工具）；不传表示全部 */
  allow?: (tool: ToolDef) => boolean,
  /**
   * 每次调用时补全身份：外部引擎的令牌只说明“是谁的引擎”，
   * 这次调用属于哪个会话、由谁触发，要在调用那一刻查（见 gateway 的 ActiveTurns）。
   * 返回 undefined 表示没有可补充的信息，沿用 caller。
   */
  enrich?: () =>
    | (Partial<Pick<CallerIdentity, 'origin' | 'conversationId' | 'background'>> & { turnId?: string })
    | undefined,
): McpServer {
  const server = new McpServer(
    { name: 'hearth', version: '0.1.0' },
    { instructions: INSTRUCTIONS },
  );

  // 静态工具 + 这位调用者已授权的手机能力
  for (const tool of executor.toolsFor(caller)) {
    if (allow && !allow(tool)) continue;
    server.registerTool(
      tool.name,
      {
        title: tool.title,
        description: tool.description,
        inputSchema: tool.input,
        annotations: {
          readOnlyHint: tool.risk === 'read',
          destructiveHint: tool.risk === 'destructive',
          idempotentHint: tool.risk === 'read',
          openWorldHint: tool.external,
        },
      },
      async (args: unknown, extra?: { requestId?: string | number }): Promise<CallToolResult> => {
        const extra1 = enrich?.();
        const callCaller: CallerIdentity = extra1
          ? {
              ...caller,
              origin: extra1.origin ?? caller.origin,
              conversationId: extra1.conversationId ?? caller.conversationId,
              // 幂等键 = 轮次 + 请求号 + 参数指纹：同一轮里重发同一个调用只执行一次，
              // 而请求号在无状态连接里可能重复，所以再带上参数指纹，避免把两次不同的写入当成一次
              idempotencyKey: extra1.turnId
                ? `${extra1.turnId}:${extra?.requestId ?? 'x'}:${fingerprint(args)}`
                : caller.idempotencyKey,
              // 外部引擎的一轮 = 一个 turnId；同一轮最多 12 次工具调用（需求 7.5）
              budgetKey: extra1.turnId ?? caller.budgetKey,
              background: extra1.background ?? caller.background,
            }
          : caller;
        const outcome = await executor.execute(tool.name, args, callCaller);
        switch (outcome.status) {
          case 'ok':
            return { content: [{ type: 'text', text: outcome.result.text }] };
          case 'pending_confirmation':
            return { content: [{ type: 'text', text: outcome.text }] };
          case 'denied':
          case 'handoff':
          case 'error':
            return { content: [{ type: 'text', text: outcome.text }], isError: true };
        }
      },
    );
  }
  return server;
}
