// SPDX-License-Identifier: MIT
/**
 * In-process ownership mark for tools mounted from the user's `mcp.json`
 * (spec/bot/v1/README.md §2.8, PC-20261216-bot-user-mcp). The Bot tool-surface
 * narrowing keeps marked definitions; it never infers ownership from the
 * `mcp__<server>__` prefix because a server name may itself contain `__`.
 *
 * @module @phone-dsh/dsh-phone-mcp/user-tool-mark
 */

/** Registry symbol, so the mark survives separate module instances in one bundle. */
export const USER_MCP_TOOL_MARK: unique symbol = Symbol.for('phone-dsh/user-mcp-tool') as never

/** Tag one definition with the owning serverName (non-enumerable, read-only). */
export function markUserMcpTool<T extends object>(definition: T, serverName: string): T {
  if (Object.isExtensible(definition) && !Object.prototype.hasOwnProperty.call(definition, USER_MCP_TOOL_MARK)) {
    Object.defineProperty(definition, USER_MCP_TOOL_MARK, { value: serverName, enumerable: false })
  }
  return definition
}

/** The owning serverName when `definition` was mounted from `mcp.json`. */
export function userMcpServerOf(definition: unknown): string | undefined {
  if (definition === null || typeof definition !== 'object') return undefined
  const value = (definition as Record<symbol, unknown>)[USER_MCP_TOOL_MARK]
  return typeof value === 'string' && value !== '' ? value : undefined
}
