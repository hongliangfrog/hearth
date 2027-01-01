/*
 * Hearth 邮件技能（MCP stdio）：email_search / email_read / email_send。
 * 凭据从环境变量读取（由 Hearth 技能网关注入）：EMAIL_ADDRESS、EMAIL_AUTH_CODE、EMAIL_IMAP_HOST、EMAIL_SMTP_HOST。
 * 安装：cd skills/email && pnpm install（或 npm install）。
 * 发送后回读“已发送”文件夹核对（需求 25.4）；核对不到时如实返回“已提交但未在发件箱找到”。
 */
import { McpServer } from '@modelcontextprotocol/sdk/server/mcp.js';
import { StdioServerTransport } from '@modelcontextprotocol/sdk/server/stdio.js';
import { ImapFlow } from 'imapflow';
import { simpleParser } from 'mailparser';
import nodemailer from 'nodemailer';
import { z } from 'zod';

const env = (k: string): string => {
  const v = process.env[k];
  if (!v) throw new Error(`缺少环境变量 ${k}`);
  return v;
};

const user = env('EMAIL_ADDRESS');
const pass = env('EMAIL_AUTH_CODE');
const imapHost = env('EMAIL_IMAP_HOST');
const smtpHost = env('EMAIL_SMTP_HOST');

async function withImap<T>(fn: (c: ImapFlow) => Promise<T>): Promise<T> {
  const client = new ImapFlow({ host: imapHost, port: 993, secure: true, auth: { user, pass }, logger: false });
  await client.connect();
  try {
    return await fn(client);
  } finally {
    await client.logout().catch(() => undefined);
  }
}

const text = (t: string) => ({ content: [{ type: 'text' as const, text: t }] });

const server = new McpServer({ name: 'hearth-email', version: '0.1.0' });

server.registerTool(
  'email_search',
  {
    description: '搜索收件箱邮件（按关键词、发件人、日期）。返回邮件 UID、发件人、主题、日期。',
    inputSchema: {
      query: z.string().max(80).optional(),
      from: z.string().max(80).optional(),
      sinceDays: z.number().int().min(1).max(365).optional(),
      limit: z.number().int().min(1).max(30).optional(),
    },
  },
  async ({ query, from, sinceDays, limit }) =>
    withImap(async (c) => {
      const lock = await c.getMailboxLock('INBOX');
      try {
        const criteria: Record<string, unknown> = {};
        if (query) criteria['text'] = query;
        if (from) criteria['from'] = from;
        criteria['since'] = new Date(Date.now() - (sinceDays ?? 30) * 86_400_000);
        const uids = ((await c.search(criteria, { uid: true })) || []).slice(-(limit ?? 15)).reverse();
        if (uids.length === 0) return text('没有找到符合条件的邮件。');
        const lines: string[] = [];
        for await (const m of c.fetch(uids, { envelope: true, uid: true }, { uid: true })) {
          const e = m.envelope;
          lines.push(`UID ${m.uid} · ${e?.date?.toISOString().slice(0, 16).replace('T', ' ')} · ${e?.from?.[0]?.address ?? ''} · ${e?.subject ?? '(无主题)'}`);
        }
        return text(lines.join('\n'));
      } finally {
        lock.release();
      }
    }),
);

server.registerTool(
  'email_read',
  {
    description: '读取一封邮件的正文（纯文本，最多 8000 字）与附件名。',
    inputSchema: { uid: z.number().int().min(1) },
  },
  async ({ uid }) =>
    withImap(async (c) => {
      const lock = await c.getMailboxLock('INBOX');
      try {
        const msg = await c.fetchOne(String(uid), { source: true }, { uid: true });
        if (!msg || !msg.source) return text(`没有找到 UID ${uid} 的邮件。`);
        const parsed = await simpleParser(msg.source);
        const body = (parsed.text ?? '').replace(/\n{3,}/g, '\n\n').slice(0, 8000);
        const att = parsed.attachments.map((a) => a.filename).filter(Boolean).join('、');
        return text(
          `发件人：${parsed.from?.text ?? ''}\n主题：${parsed.subject ?? ''}\n日期：${parsed.date?.toISOString() ?? ''}\n${att ? `附件：${att}\n` : ''}\n${body}`,
        );
      } finally {
        lock.release();
      }
    }),
);

server.registerTool(
  'email_send',
  {
    description: '发送一封邮件（纯文本）。需要主人确认后才会被调用。发送后会在“已发送”里核对。',
    inputSchema: {
      to: z.array(z.string().email()).min(1).max(10),
      cc: z.array(z.string().email()).max(10).optional(),
      subject: z.string().min(1).max(200),
      body: z.string().min(1).max(20_000),
      inReplyTo: z.string().max(300).optional(),
    },
  },
  async ({ to, cc, subject, body, inReplyTo }) => {
    const transport = nodemailer.createTransport({ host: smtpHost, port: 465, secure: true, auth: { user, pass } });
    const info = await transport.sendMail({ from: user, to, cc, subject, text: body, inReplyTo, references: inReplyTo });
    // 回读核对：在已发送文件夹按 Message-ID 查找（部分邮箱不会自动保存，查不到时如实说明）
    let verified = false;
    try {
      verified = await withImap(async (c) => {
        const boxes = await c.list();
        const sent = boxes.find((b) => b.specialUse === '\\Sent') ?? boxes.find((b) => /sent|已发送/i.test(b.path));
        if (!sent) return false;
        const lock = await c.getMailboxLock(sent.path);
        try {
          const found = await c.search({ header: { 'message-id': info.messageId } }, { uid: true });
          return Array.isArray(found) && found.length > 0;
        } finally {
          lock.release();
        }
      });
    } catch {
      verified = false;
    }
    return text(
      verified
        ? `已发送并在发件箱核对到：${subject} → ${to.join(', ')}`
        : `已提交给邮件服务器（${info.response ?? 'OK'}），但没有在“已发送”里找到这封邮件，请主人留意是否送达。`,
    );
  },
);

await server.connect(new StdioServerTransport());
