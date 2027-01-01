import { createHmac, randomBytes, timingSafeEqual } from 'node:crypto';
import { newId, nowIso } from '@hearth/core';
import type { Db } from '../db.js';

export type TokenKind = 'device' | 'engine';
/** device：手机上运行的智能体（模型在云端），MCP 只暴露主人授权范围内的工具 */
export type TokenScope = 'api' | 'mcp' | 'llm' | 'device';

export interface Principal {
  tokenId: string;
  kind: TokenKind;
  householdId: string;
  memberId: string;
  engineId: string | null;
  scopes: TokenScope[];
  label: string;
}

interface TokenRow {
  id: string;
  token_hash: string;
  kind: TokenKind;
  household_id: string;
  member_id: string;
  engine_id: string | null;
  label: string;
  scopes: string;
  revoked_at: string | null;
}

export interface TokenInfo {
  id: string;
  kind: TokenKind;
  label: string;
  memberId: string;
  engineId: string | null;
  scopes: TokenScope[];
  createdAt: string;
  lastUsedAt: string | null;
  revokedAt: string | null;
}

const TOKEN_PREFIX = 'hth_';

/**
 * 访问令牌。
 * - 明文格式：`hth_<43 位 base64url>`，只在签发时返回一次；
 * - 库中只存 HMAC-SHA256(secret, token) 摘要，数据库泄露也无法还原令牌；
 * - 更换 HEARTH_SECRET 会使全部令牌失效。
 */
export class TokenRepo {
  constructor(
    private readonly db: Db,
    private readonly secret: string,
  ) {}

  private digest(token: string): string {
    return createHmac('sha256', this.secret).update(token).digest('hex');
  }

  issue(input: {
    kind: TokenKind;
    householdId: string;
    memberId: string;
    engineId?: string;
    label: string;
    scopes: TokenScope[];
  }): { id: string; token: string } {
    const token = TOKEN_PREFIX + randomBytes(32).toString('base64url');
    const id = newId('tok');
    this.db
      .prepare(
        `INSERT INTO access_token (id, token_hash, kind, household_id, member_id, engine_id, label, scopes, created_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`,
      )
      .run(
        id,
        this.digest(token),
        input.kind,
        input.householdId,
        input.memberId,
        input.engineId ?? null,
        input.label,
        JSON.stringify(input.scopes),
        nowIso(),
      );
    return { id, token };
  }

  /** 校验令牌，成功返回调用者身份；无效、已吊销或格式错误时返回 undefined。 */
  verify(token: string): Principal | undefined {
    if (!token.startsWith(TOKEN_PREFIX) || token.length > 128) return undefined;
    const hash = this.digest(token);
    const row = this.db
      .prepare<
        [string],
        TokenRow
      >('SELECT id, token_hash, kind, household_id, member_id, engine_id, label, scopes, revoked_at FROM access_token WHERE token_hash = ?')
      .get(hash);
    if (!row || row.revoked_at !== null) return undefined;
    // 索引查找已完成匹配；此处再做一次常量时间比较作为纵深防御
    if (!timingSafeEqual(Buffer.from(row.token_hash, 'hex'), Buffer.from(hash, 'hex')))
      return undefined;

    this.db.prepare('UPDATE access_token SET last_used_at = ? WHERE id = ?').run(nowIso(), row.id);
    return {
      tokenId: row.id,
      kind: row.kind,
      householdId: row.household_id,
      memberId: row.member_id,
      engineId: row.engine_id,
      scopes: JSON.parse(row.scopes) as TokenScope[],
      label: row.label,
    };
  }

  revoke(id: string): boolean {
    const r = this.db
      .prepare('UPDATE access_token SET revoked_at = ? WHERE id = ? AND revoked_at IS NULL')
      .run(nowIso(), id);
    return r.changes > 0;
  }

  list(householdId: string): TokenInfo[] {
    return this.db
      .prepare<
        [string],
        {
          id: string;
          kind: TokenKind;
          label: string;
          member_id: string;
          engine_id: string | null;
          scopes: string;
          created_at: string;
          last_used_at: string | null;
          revoked_at: string | null;
        }
      >(
        'SELECT id, kind, label, member_id, engine_id, scopes, created_at, last_used_at, revoked_at FROM access_token WHERE household_id = ? ORDER BY created_at',
      )
      .all(householdId)
      .map((r) => ({
        id: r.id,
        kind: r.kind,
        label: r.label,
        memberId: r.member_id,
        engineId: r.engine_id,
        scopes: JSON.parse(r.scopes) as TokenScope[],
        createdAt: r.created_at,
        lastUsedAt: r.last_used_at,
        revokedAt: r.revoked_at,
      }));
  }
}
