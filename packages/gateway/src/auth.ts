import type { FastifyReply, FastifyRequest } from 'fastify';
import { HearthError } from '@hearth/core';
import type { Principal, Store, TokenScope } from '@hearth/store';

declare module 'fastify' {
  interface FastifyRequest {
    principal?: Principal;
  }
}

/** 从 Authorization: Bearer <token> 中取出令牌。 */
export function bearerToken(req: FastifyRequest): string | undefined {
  const header = req.headers.authorization;
  if (!header) return undefined;
  const [scheme, value] = header.split(' ', 2);
  return scheme?.toLowerCase() === 'bearer' && value ? value.trim() : undefined;
}

/**
 * 鉴权钩子：所有接口都必须携带有效令牌，且令牌具有对应的作用域。
 * “只监听本机”不是安全边界：本机上的其他程序同样可以访问这些端口。
 */
export function requireScope(store: Store, scope: TokenScope) {
  return async (req: FastifyRequest, _reply: FastifyReply): Promise<void> => {
    const token = bearerToken(req);
    if (!token) throw new HearthError('unauthorized', '缺少访问令牌', 401);
    const principal = store.tokens.verify(token);
    if (!principal) throw new HearthError('unauthorized', '访问令牌无效或已吊销', 401);
    if (!principal.scopes.includes(scope)) {
      throw new HearthError('forbidden', `该令牌没有 ${scope} 权限`, 403);
    }
    req.principal = principal;
  };
}

export function principalOf(req: FastifyRequest): Principal {
  if (!req.principal) throw new HearthError('unauthorized', '未鉴权', 401);
  return req.principal;
}
