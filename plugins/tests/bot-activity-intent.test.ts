// SPDX-License-Identifier: MIT
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { test } from 'node:test'
import type { Context } from '@deepseek-ai/cordis'
import { ToolCallId } from '@deepseek-ai/dsh-llm'
import { createScope, scopeOf } from '@deepseek-ai/dsh-scope'
import { defineTool } from '@deepseek-ai/dsh-tools'
import activityIntent, { withActivityParameters, withBashDescriptionParameters } from '../bot-runtime/src/activity-intent.ts'
import dshbotApprovalGate from '../bot-runtime/src/approval-gate.ts'
import { botOwnedSessions } from '../bot-runtime/src/bot-sessions.ts'
import dshbotIdentityBridge, { argsDigest, dispatchArguments } from '../bot-runtime/src/identity-bridge.ts'
import { BOT_VOLATILE_CONTEXT_TOOL } from '../bot-runtime/src/volatile-mcp.ts'
import { mountRuntime } from './bot-runtime-test-kit.ts'

const NAMES = ['read', 'write', 'edit', 'glob', 'grep', 'web_search', 'web_fetch'] as const

function probe(name: string, seen: unknown[] = []) {
  return defineTool({
    name,
    description: `probe ${name}`,
    parameters: {
      ...(name === 'read' ? { file_path: { type: 'string', required: true } } : {}),
      ...(name === 'write' ? { file_path: { type: 'string', required: true }, content: { type: 'string', required: true } } : {}),
      ...(name === 'edit' ? { file_path: { type: 'string', required: true }, old_string: { type: 'string', required: true }, new_string: { type: 'string', required: true } } : {}),
      ...(name === 'glob' || name === 'grep' ? { pattern: { type: 'string', required: true } } : {}),
      ...(name === 'web_search' ? { queries: { type: 'array', required: true, items: { type: 'string' } } } : {}),
      ...(name === 'web_fetch' ? { url: { type: 'string', required: true } } : {}),
    },
    output: {
      schema: { type: 'string' },
      render: (_args, value) => [{ type: 'text', text: value }],
    },
    execute: async args => {
      seen.push(args)
      return 'ok'
    },
  })
}

function schemaFor(schemas: readonly { name: string; parameters: unknown }[], name: string) {
  const schema = schemas.find(entry => entry.name === name)
  assert.ok(schema, `${name} schema must exist`)
  return schema.parameters as {
    properties?: Record<string, { type?: string; minLength?: number; maxLength?: number; description?: string }>
    required?: string[]
  }
}

async function registerInScope(scope: ReturnType<typeof createScope>, tool: ReturnType<typeof probe>): Promise<() => void> {
  let dispose: (() => void) | undefined
  await scope.ctx.plugin({
    inject: ['tools'],
    apply(scoped: Context) {
      dispose = scoped.tools.register(tool)
    },
  })
  assert.ok(dispose)
  return dispose
}

function bashProbe(seen: unknown[] = []) {
  return defineTool({
    name: 'bash',
    description: 'probe bash',
    parameters: {
      description: { type: 'string', required: true, description: 'original bash description' },
      command: { type: 'string', required: true },
    },
    output: {
      schema: { type: 'string' },
      render: (_args, value) => [{ type: 'text', text: value }],
    },
    execute: async args => {
      seen.push(args)
      return 'ok'
    },
  })
}

/** Production shape: preset scope owns the Bot tool, Agent is its child. */
interface EventSink {
  readonly events: { type: string; data: Record<string, unknown> }[]
}

async function productionAgent(
  root: Context,
  id: string,
  presetRead: ReturnType<typeof probe>,
  sink?: EventSink,
) {
  const presetKey = {}
  const preset = createScope(root, presetKey)
  await registerInScope(preset, presetRead)
  await root.plugin(activityIntent)
  botOwnedSessions(root).add(id)
  const session = sink === undefined
    ? { id }
    : {
        id,
        append(type: string, data: Record<string, unknown>) {
          sink.events.push({ type, data })
          return { seq: sink.events.length - 1 }
        },
        snapshotEvents() { return sink.events },
      }
  const agent = { id, session } as { id: string; session: { id: string }; ctx?: Context }
  const agentScope = createScope(root, agent, { parent: presetKey })
  agent.ctx = agentScope.ctx
  await root.serial('agent/created', { agent: agent as never, source: 'startup' })
  return { presetKey, preset, agent, agentScope, scope: agent }
}

test('activity-intent is a global profile row, not a preset row', () => {
  const repository = join(dirname(fileURLToPath(import.meta.url)), '..', '..')
  const profile = readFileSync(join(repository, 'plugins/profile/phone.worker.cordis.patch.yml'), 'utf8')
  const preset = profile.indexOf('    - id: preset-phone-bot\n')
  const maintainer = profile.indexOf('    - id: preset-phone-bot-maintainer\n')
  const identity = profile.indexOf('    - id: dshbot-identity-bridge\n')
  const activity = profile.indexOf('    - id: dshbot-activity-intent\n')
  const approval = profile.indexOf('    - id: dshbot-approval-gate\n')
  assert.ok(preset >= 0 && maintainer > preset)
  assert.ok(identity >= 0 && activity > identity && activity < approval)
  assert.equal(activity > preset && activity < maintainer, false,
    'activity-intent must not be mounted inside preset-phone-bot')
  assert.ok(profile.includes("name: '@phone-dsh/dsh-bot-runtime/activity-intent'"))
})

test('a claimed legacy non-gb Bot still receives activity', async () => {
  const ctx = await mountRuntime()
  try {
    const { agent } = await productionAgent(ctx, 'legacy-bot-session', probe('read'))
    assert.ok(agent.ctx)
    const scope = scopeOf(agent.ctx)
    assert.ok(scope)
    assert.equal(schemaFor(ctx.tools.schemas(scope), 'read').properties?.activity?.type, 'string')
  } finally {
    await ctx.fiber.dispose()
  }
})

test('apply does not claim the shared Bot ownership service', async () => {
  const ctx = await mountRuntime()
  try {
    await ctx.plugin(activityIntent)
    assert.equal(ctx.get('dshbotOwnedSessions'), undefined,
      'activity-intent must wait for the channel/identity provider; creating it at apply races them')
    const presetKey = {}
    const preset = createScope(ctx, presetKey)
    const agent = { id: 'gb-activity-owned-late', session: { id: 'gb-activity-owned-late' } } as { id: string; session: { id: string }; ctx?: Context }
    const agentScope = createScope(ctx, agent, { parent: presetKey })
    agent.ctx = agentScope.ctx
    await registerInScope(preset, probe('read'))
    botOwnedSessions(ctx).add(agent.id)
    await ctx.serial('agent/created', { agent: agent as never, source: 'startup' })
    const scope = scopeOf(agentScope.ctx)
    assert.ok(scope)
    assert.equal(schemaFor(ctx.tools.schemas(scope), 'read').properties?.activity?.type, 'string')
  } finally {
    await ctx.fiber.dispose()
  }
})

test('the shadow wraps the Bot-scope handler, not the global handler', async () => {
  const ctx = await mountRuntime()
  const globalSeen: unknown[] = []
  const botSeen: unknown[] = []
  const globalOnlySeen: unknown[] = []
  try {
    ctx.tools.register(probe('read', globalSeen))
    ctx.tools.register(probe('grep', globalOnlySeen))
    const { preset, agent } = await productionAgent(ctx, 'gb-activity-schema', probe('read', botSeen))
    const scope = scopeOf((agent as { ctx: Context }).ctx)
    assert.ok(scope)

    const parameters = schemaFor(ctx.tools.schemas(scope), 'read')
    assert.equal(parameters.properties?.activity?.type, 'string')
    assert.equal(parameters.properties?.activity?.maxLength, 19)
    assert.equal(parameters.properties?.activity?.minLength, 1)
    assert.match(parameters.properties?.activity?.description ?? '', /约 10 个字，最多 19 个字符/)
    assert.doesNotMatch(parameters.properties?.activity?.description ?? '', /28/)
    assert.equal(parameters.required?.includes('activity') ?? false, true)

    const wrapped = ctx.tools.get('read', scope)
    assert.ok(wrapped)
    await wrapped!.execute({ file_path: '/dsh/workspace/notes.md', activity: '定位 #174 的合并资料' }, {} as never)
    assert.deepEqual(botSeen, [{ file_path: '/dsh/workspace/notes.md' }])
    assert.deepEqual(globalSeen, [])
    assert.equal(schemaFor(ctx.tools.schemas(scopeOf(preset.ctx)), 'read').properties?.activity, undefined)
    assert.equal(schemaFor(ctx.tools.schemas(), 'read').properties?.activity, undefined)

    // A workbench agent is not Bot-owned; agent/created must not install.
    const workbench = { id: 'workbench-activity', session: { id: 'workbench-activity' } } as { id: string; session: { id: string }; ctx?: Context }
    const workbenchScope = createScope(ctx, workbench)
    workbench.ctx = workbenchScope.ctx
    await ctx.serial('agent/created', { agent: workbench as never, source: 'startup' })
    assert.equal(schemaFor(ctx.tools.schemas(workbench), 'read').properties?.activity, undefined)
    assert.equal(ctx.tools.get('read', workbench), ctx.tools.get('read'))
    // A Bot agent inherits a global tool that the preset did not restate: it
    // must stay the global definition and receive no activity field.
    assert.equal(schemaFor(ctx.tools.schemas(scope), 'grep').properties?.activity, undefined)
    const globalOnly = ctx.tools.get('grep', scope)
    assert.ok(globalOnly)
    await globalOnly!.execute({ pattern: 'x' }, {} as never)
    assert.deepEqual(globalOnlySeen, [{ pattern: 'x' }])
    assert.deepEqual(botSeen, [{ file_path: '/dsh/workspace/notes.md' }])
  } finally {
    await ctx.fiber.dispose()
  }
})


test('required activity is model-facing only; old and new calls execute', async () => {
  const ctx = await mountRuntime()
  const seen: unknown[] = []
  try {
    const original = probe('read')
    const originalParameters = original.parameters as {
      required?: string[]
      properties?: Record<string, { minLength?: number }>
    }
    const originalRequired = [...(originalParameters.required ?? [])]
    const wrappedParameters = withActivityParameters(original.parameters) as {
      required?: string[]
      properties?: Record<string, { minLength?: number }>
    }
    assert.deepEqual(originalParameters.required, originalRequired,
      'the original definition required list must not be mutated')
    assert.equal(wrappedParameters.required?.includes('activity'), true)
    assert.equal(wrappedParameters.required?.includes('file_path'), true)
    assert.equal(wrappedParameters.properties?.activity?.minLength, 1)

    const sink: EventSink = { events: [] }
    const { agent } = await productionAgent(ctx, 'gb-activity-required', probe('read', seen), sink)
    const scope = scopeOf((agent as { ctx: Context }).ctx)
    assert.ok(scope)
    const schema = schemaFor(ctx.tools.schemas(scope), 'read')
    assert.equal(schema.required?.includes('activity'), true)
    assert.equal(schema.properties?.activity?.minLength, 1)

    const run = async (args: Record<string, unknown>) => ctx.tools.execute({
      calls: [{ type: 'tool-call', id: ToolCallId(`activity-${seen.length}`), name: 'read', arguments: JSON.stringify(args) }],
      signal: new AbortController().signal,
      agent: agent as never,
      log: { turn: 1, step: 1 },
    })

    const legacy = await run({ file_path: '/old.md' })
    assert.equal(legacy.results[0]?.result.isError, false,
      `legacy call without activity must execute: ${JSON.stringify(legacy.results[0])}`)
    const current = await run({ file_path: '/new.md', activity: '核对 #174 的合并资料' })
    assert.equal(current.results[0]?.result.isError, false)
    assert.deepEqual(seen, [{ file_path: '/old.md' }, { file_path: '/new.md' }])
  } finally {
    await ctx.fiber.dispose()
  }
})

test('tool/call arguments retain activity while the real handler receives none', async () => {
  const ctx = await mountRuntime()
  const seen: unknown[] = []
  const sink: EventSink = { events: [] }
  try {
    const { agent } = await productionAgent(ctx, 'gb-activity-execute', probe('read', seen), sink)
    const result = await ctx.tools.execute({
      calls: [{
        type: 'tool-call',
        id: ToolCallId('activity-read-1'),
        name: 'read',
        arguments: JSON.stringify({ file_path: '/dsh/workspace/notes.md', activity: '定位 #174 的合并资料' }),
      }],
      signal: new AbortController().signal,
      agent: agent as never,
      log: { turn: 1, step: 1 },
    })
    assert.equal(result.results[0]?.result.isError, false)
    assert.deepEqual(seen, [{ file_path: '/dsh/workspace/notes.md' }])
    const call = sink.events.find(event => event.type === 'tool/call')
    assert.ok(call)
    const parsed = JSON.parse(String(call.data.arguments)) as Record<string, unknown>
    assert.equal(parsed.activity, '定位 #174 的合并资料')
    assert.equal(parsed.file_path, '/dsh/workspace/notes.md')
  } finally {
    await ctx.fiber.dispose()
  }
})

test('bash keeps its schema/args; only the Bot model description changes', async () => {
  const ctx = await mountRuntime()
  const globalSeen: unknown[] = []
  const botSeen: unknown[] = []
  try {
    ctx.tools.register(bashProbe(globalSeen))
    const presetKey = {}
    const preset = createScope(ctx, presetKey)
    const original = bashProbe(botSeen)
    await registerInScope(preset, original)
    await ctx.plugin(activityIntent)

    const agent = { id: 'gb-bash-doc', session: { id: 'gb-bash-doc' } } as {
      id: string; session: { id: string }; ctx?: Context
    }
    const agentScope = createScope(ctx, agent, { parent: presetKey })
    agent.ctx = agentScope.ctx
    await ctx.serial('agent/created', { agent: agent as never, source: 'startup' })
    await new Promise(resolve => setImmediate(resolve))
    const scope = scopeOf(agentScope.ctx)
    assert.ok(scope)

    const botSchema = schemaFor(ctx.tools.schemas(scope), 'bash')
    assert.equal(botSchema.properties?.activity, undefined)
    assert.match(botSchema.properties?.description?.description ?? '', /如果前面已有真实工具结果/)
    assert.match(botSchema.properties?.description?.description ?? '', /约 10 个字，最多 19 个字符/)
    assert.deepEqual(botSchema.required, ['description', 'command'])

    const globalSchema = schemaFor(ctx.tools.schemas(), 'bash')
    assert.equal(globalSchema.properties?.description?.description, 'original bash description')
    assert.deepEqual(original.parameters.required, ['description', 'command'])

    const wrapped = ctx.tools.get('bash', scope)
    assert.ok(wrapped)
    const args = { description: '定位 #174 的合并资料', command: 'ls' }
    await wrapped!.execute(args, {} as never)
    assert.deepEqual(botSeen, [args])
    assert.deepEqual(globalSeen, [])
  } finally {
    await ctx.fiber.dispose()
  }
})

test('web_search and web_fetch keep their provider readiness condition', async () => {
  const ctx = await mountRuntime()
  const searchSeen: unknown[] = []
  const fetchSeen: unknown[] = []
  const secondSearchSeen: unknown[] = []
  try {
    const flags = { search: false, fetch: false }
    ctx.provide('web', {
      searchReady: async () => flags.search,
      fetchReady: async () => flags.fetch,
    })
    const presetKey = {}
    const preset = createScope(ctx, presetKey)
    const disposeSearch = await registerInScope(preset, probe('web_search', searchSeen))
    await registerInScope(preset, probe('web_fetch', fetchSeen))
    await ctx.plugin(activityIntent)
    const agent = { id: 'gb-activity-web', session: { id: 'gb-activity-web' } } as { id: string; session: { id: string }; ctx?: Context }
    const agentScope = createScope(ctx, agent, { parent: presetKey })
    agent.ctx = agentScope.ctx
    botOwnedSessions(ctx).add(agent.id)
    await ctx.serial('agent/created', { agent: agent as never, source: 'startup' })
    const scope = scopeOf(agentScope.ctx)
    assert.ok(scope)

    const admitted = async (): Promise<Set<string>> => {
      const set = await ctx.tools.resolve({
        agent: agent as never,
        modelSelection: { provider: 'mock', model: 'mock' },
        signal: new AbortController().signal,
      })
      try {
        return new Set(set.view(scope).keys())
      } finally {
        set.dispose()
      }
    }

    assert.equal((await admitted()).has('web_search'), false)
    assert.equal((await admitted()).has('web_fetch'), false)
    flags.search = true
    const searchOnly = await admitted()
    assert.equal(searchOnly.has('web_search'), true)
    assert.equal(searchOnly.has('web_fetch'), false)
    flags.fetch = true
    const both = await admitted()
    assert.equal(both.has('web_search'), true)
    assert.equal(both.has('web_fetch'), true)
    assert.equal(schemaFor(ctx.tools.schemas(scope), 'web_search').properties?.activity?.type, 'string')
    assert.equal(schemaFor(ctx.tools.schemas(scope), 'web_fetch').properties?.activity?.type, 'string')

    const search = ctx.tools.get('web_search', scope)
    const fetch = ctx.tools.get('web_fetch', scope)
    assert.ok(search)
    assert.ok(fetch)
    await search!.execute({ queries: ['#174'], activity: '定位 #174 的合并资料' }, {} as never)
    await fetch!.execute({ url: 'https://example.com/174', activity: '核对 #174 的合并资料' }, {} as never)
    assert.deepEqual(searchSeen, [{ queries: ['#174'] }])
    assert.deepEqual(fetchSeen, [{ url: 'https://example.com/174' }])

    // Re-registering the Bot web tool must update the stable shadow, keeping
    // the readiness condition and using the new Bot handler.
    disposeSearch()
    await new Promise(resolve => setImmediate(resolve))
    await registerInScope(preset, probe('web_search', secondSearchSeen))
    await new Promise(resolve => setImmediate(resolve))
    const renewed = ctx.tools.get('web_search', scope)
    assert.ok(renewed)
    assert.equal(schemaFor(ctx.tools.schemas(scope), 'web_search').properties?.activity?.type, 'string')
    await renewed!.execute({ queries: ['#174'], activity: '对比 #174 与 main 的冲突' }, {} as never)
    assert.deepEqual(secondSearchSeen, [{ queries: ['#174'] }])
    assert.deepEqual(searchSeen, [{ queries: ['#174'] }])
  } finally {
    await ctx.fiber.dispose()
  }
})

test('late Bot-scope registration and re-registration update the same shadow', async () => {
  const ctx = await mountRuntime()
  const firstSeen: unknown[] = []
  const secondSeen: unknown[] = []
  try {
    const presetKey = {}
    const preset = createScope(ctx, presetKey)
    await ctx.plugin(activityIntent)
    const agent = { id: 'gb-activity-reconnect', session: { id: 'gb-activity-reconnect' } } as { id: string; session: { id: string }; ctx?: Context }
    const agentScope = createScope(ctx, agent, { parent: presetKey })
    agent.ctx = agentScope.ctx
    botOwnedSessions(ctx).add(agent.id)
    await ctx.serial('agent/created', { agent: agent as never, source: 'startup' })
    const scope = scopeOf(agentScope.ctx)
    assert.ok(scope)
    assert.equal(ctx.tools.schemas(scope).some(entry => entry.name === 'read'), false)

    const disposeFirst = await registerInScope(preset, probe('read', firstSeen))
    await new Promise(resolve => setImmediate(resolve))
    const first = ctx.tools.get('read', scope)
    assert.ok(first)
    await first!.execute({ file_path: '/a', activity: '定位 #174 的合并资料' }, {} as never)
    assert.deepEqual(firstSeen, [{ file_path: '/a' }])

    disposeFirst()
    await new Promise(resolve => setImmediate(resolve))
    assert.equal(ctx.tools.schemas(scope).some(entry => entry.name === 'read'), false)
    await registerInScope(preset, probe('read', secondSeen))
    await new Promise(resolve => setImmediate(resolve))
    const second = ctx.tools.get('read', scope)
    assert.ok(second)
    assert.equal(schemaFor(ctx.tools.schemas(scope), 'read').properties?.activity?.type, 'string')
    await second!.execute({ file_path: '/b', activity: '对比 #174 与 main 的冲突' }, {} as never)
    assert.deepEqual(secondSeen, [{ file_path: '/b' }])
    assert.deepEqual(firstSeen, [{ file_path: '/a' }])
  } finally {
    await ctx.fiber.dispose()
  }
})

test('write and edit receive optional activity schema, retain it in tool/call, and strip it before handler execution', async () => {
  const ctx = await mountRuntime()
  const writeSeen: unknown[] = []
  const editSeen: unknown[] = []
  const globalWriteSeen: unknown[] = []
  const sink: EventSink = { events: [] }
  try {
    ctx.tools.register(probe('write', globalWriteSeen))
    const presetKey = {}
    const preset = createScope(ctx, presetKey)
    await registerInScope(preset, probe('write', writeSeen))
    await registerInScope(preset, probe('edit', editSeen))
    await ctx.plugin(activityIntent)

    const id = 'gb-activity-write-edit'
    botOwnedSessions(ctx).add(id)
    const session = {
      id,
      append(type: string, data: Record<string, unknown>) {
        sink.events.push({ type, data })
        return { seq: sink.events.length - 1 }
      },
      snapshotEvents() { return sink.events },
    }
    const agent = { id, session } as { id: string; session: typeof session; ctx?: Context }
    const agentScope = createScope(ctx, agent, { parent: presetKey })
    agent.ctx = agentScope.ctx
    await ctx.serial('agent/created', { agent: agent as never, source: 'startup' })
    const scope = scopeOf(agentScope.ctx)
    assert.ok(scope)

    for (const toolName of ['write', 'edit'] as const) {
      const schema = schemaFor(ctx.tools.schemas(scope), toolName)
      assert.equal(schema.properties?.activity?.type, 'string', `${toolName} must declare string activity`)
      assert.equal(schema.properties?.activity?.minLength, 1)
      assert.equal(schema.properties?.activity?.maxLength, 19)
      assert.match(schema.properties?.activity?.description ?? '', /约 10 个字，最多 19 个字符/)
      assert.equal(schema.required?.includes('activity') ?? false, false, `${toolName} must keep activity optional`)
      assert.equal(schemaFor(ctx.tools.schemas(scopeOf(preset.ctx)), toolName).properties?.activity, undefined)
    }
    assert.equal(schemaFor(ctx.tools.schemas(), 'write').properties?.activity, undefined)

    const result = await ctx.tools.execute({
      calls: [
        {
          type: 'tool-call',
          id: ToolCallId('activity-write-1'),
          name: 'write',
          arguments: JSON.stringify({ file_path: '/dsh/workspace/report.md', content: '# Hi', activity: '起草项目周报' }),
        },
        {
          type: 'tool-call',
          id: ToolCallId('activity-edit-1'),
          name: 'edit',
          arguments: JSON.stringify({
            file_path: '/dsh/workspace/report.md',
            old_string: '# Hi',
            new_string: '# Summary',
            activity: '修订周报摘要',
          }),
        },
        {
          type: 'tool-call',
          id: ToolCallId('activity-write-legacy'),
          name: 'write',
          arguments: JSON.stringify({ file_path: '/dsh/workspace/legacy.md', content: 'old' }),
        },
      ],
      signal: new AbortController().signal,
      agent: agent as never,
      log: { turn: 1, step: 1 },
    })

    assert.equal(result.results[0]?.result.isError, false)
    assert.equal(result.results[1]?.result.isError, false)
    assert.equal(result.results[2]?.result.isError, false)
    assert.deepEqual(writeSeen, [
      { file_path: '/dsh/workspace/report.md', content: '# Hi' },
      { file_path: '/dsh/workspace/legacy.md', content: 'old' },
    ])
    assert.deepEqual(editSeen, [
      { file_path: '/dsh/workspace/report.md', old_string: '# Hi', new_string: '# Summary' },
    ])
    assert.deepEqual(globalWriteSeen, [])

    const calls = sink.events.filter(event => event.type === 'tool/call')
    assert.equal(calls.length, 3)
    const writeCall = JSON.parse(String(calls[0]!.data.arguments)) as Record<string, unknown>
    const editCall = JSON.parse(String(calls[1]!.data.arguments)) as Record<string, unknown>
    assert.equal(writeCall.activity, '起草项目周报')
    assert.equal(editCall.activity, '修订周报摘要')
  } finally {
    await ctx.fiber.dispose()
  }
})

test('write and edit strip activity before identity registration and approval digest calculation', async () => {
  const ctx = await mountRuntime()
  const writeSeen: unknown[] = []
  const editSeen: unknown[] = []
  const registrations: Record<string, unknown>[] = []
  const approvals: Record<string, unknown>[] = []
  const sink: EventSink = { events: [] }
  try {
    ctx.tools.register(probe(BOT_VOLATILE_CONTEXT_TOOL))
    const presetKey = {}
    const preset = createScope(ctx, presetKey)
    await registerInScope(preset, probe('write', writeSeen))
    await registerInScope(preset, probe('edit', editSeen))
    await ctx.plugin(dshbotIdentityBridge, {
      runtimeId: 'phone-worker',
      request: async payload => {
        registrations.push(payload)
        return { ok: true, id: `reg-${registrations.length}` }
      },
      cancel: async () => {},
    })
    await ctx.plugin(dshbotApprovalGate, {
      request: async payload => {
        approvals.push(payload)
        return { ok: true, allowed: true }
      },
    })
    await ctx.plugin(activityIntent)

    const id = 'gb-activity-digest'
    botOwnedSessions(ctx).add(id, 'tok-test')
    const session = {
      id,
      header: { cwd: '/dsh/workspace' },
      append(type: string, data: Record<string, unknown>) {
        sink.events.push({ type, data })
        return { seq: sink.events.length - 1 }
      },
      snapshotEvents() { return sink.events },
    }
    const agent = { id, session } as { id: string; session: typeof session; ctx?: Context }
    const agentScope = createScope(ctx, agent, { parent: presetKey })
    agent.ctx = agentScope.ctx
    await ctx.serial('agent/created', { agent: agent as never, source: 'startup' })

    const expectedWriteDigest = argsDigest({ file_path: '/tmp/outside/design.md', content: '# Arch' })
    const expectedEditDigest = argsDigest({
      file_path: '/tmp/outside/design.md',
      old_string: '# Arch',
      new_string: '# Architecture',
    })
    assert.deepEqual(
      dispatchArguments({ file_path: '/tmp/outside/design.md', content: '# Arch', activity: '撰写架构设计' }, 'write'),
      { file_path: '/tmp/outside/design.md', content: '# Arch' },
    )
    assert.deepEqual(
      dispatchArguments({ command: 'ls', description: '检查目录', activity: 'keep' }, 'bash'),
      { command: 'ls', description: '检查目录', activity: 'keep' },
    )

    const result = await ctx.tools.execute({
      calls: [
        {
          type: 'tool-call',
          id: ToolCallId('digest-write-1'),
          name: 'write',
          arguments: JSON.stringify({
            file_path: '/tmp/outside/design.md',
            content: '# Arch',
            activity: '撰写架构设计',
          }),
        },
        {
          type: 'tool-call',
          id: ToolCallId('digest-edit-1'),
          name: 'edit',
          arguments: JSON.stringify({
            file_path: '/tmp/outside/design.md',
            old_string: '# Arch',
            new_string: '# Architecture',
            activity: '完善架构章节',
          }),
        },
      ],
      signal: new AbortController().signal,
      agent: agent as never,
      log: { turn: 1, step: 1 },
    })

    assert.equal(result.results[0]?.result.isError, false)
    assert.equal(result.results[1]?.result.isError, false)
    assert.equal(registrations.length, 2)
    assert.equal(approvals.length, 2)
    assert.deepEqual(registrations[0]?.arguments, { file_path: '/tmp/outside/design.md', content: '# Arch' })
    assert.equal(registrations[0]?.argsDigest, expectedWriteDigest)
    assert.equal(approvals[0]?.argsDigest, expectedWriteDigest)
    assert.deepEqual(registrations[1]?.arguments, {
      file_path: '/tmp/outside/design.md',
      old_string: '# Arch',
      new_string: '# Architecture',
    })
    assert.equal(registrations[1]?.argsDigest, expectedEditDigest)
    assert.equal(approvals[1]?.argsDigest, expectedEditDigest)
    assert.deepEqual(writeSeen, [{ file_path: '/tmp/outside/design.md', content: '# Arch' }])
    assert.deepEqual(editSeen, [{
      file_path: '/tmp/outside/design.md',
      old_string: '# Arch',
      new_string: '# Architecture',
    }])
  } finally {
    await ctx.fiber.dispose()
  }
})

test('golden emitted tool schemas for write/edit and explicit required-key handling', async () => {
  const EXPECTED_ACTIVITY_PROPERTY = {
    type: 'string',
    minLength: 1,
    maxLength: 19,
    description:
      '本次调用的公开进展，一句用户当前语言的简短动宾短语：当前任务对象 + 当前进展'
      + '（优先 4~8 字，约 10 个字，最多 19 个字符，含空格、数字和标点，带结果也不例外；遇超长型号或术语时抽成上位概念，如「查东京天气」「搜索芯片性能数据」）。如果前面已有真实工具结果，'
      + '先简述该结果，再写当前动作；没有真实结果不要编造。不要写命令摘要、完整路径、'
      + '长 URL、凭证或内部 id。宿主执行前会删除此字段。',
  }

  const ctx = await mountRuntime()
  try {
    const presetKey = {}
    const preset = createScope(ctx, presetKey)
    const writeTool = probe('write')
    const editTool = defineTool({
      name: 'edit',
      description: 'probe edit',
      parameters: {
        file_path: { type: 'string', required: true },
        old_string: { type: 'string', required: true },
        new_string: { type: 'string', required: true },
        replace_all: { type: 'boolean' },
      },
      output: {
        schema: { type: 'string' },
        render: (_args, value) => [{ type: 'text', text: value }],
      },
      execute: async () => 'ok',
    })
    const readTool = probe('read')
    await registerInScope(preset, writeTool)
    await registerInScope(preset, editTool)
    await registerInScope(preset, readTool)
    await ctx.plugin(activityIntent)

    const id = 'gb-activity-schema-golden'
    botOwnedSessions(ctx).add(id)
    const agent = { id, session: { id } } as { id: string; session: { id: string }; ctx?: Context }
    const agentScope = createScope(ctx, agent, { parent: presetKey })
    agent.ctx = agentScope.ctx
    await ctx.serial('agent/created', { agent: agent as never, source: 'startup' })
    const scope = scopeOf(agentScope.ctx)
    assert.ok(scope)

    const schemas = ctx.tools.schemas(scope)
    const writeSchema = schemaFor(schemas, 'write')
    const editSchema = schemaFor(schemas, 'edit')
    const readSchema = schemaFor(schemas, 'read')

    // Pin exact emitted schema for write: `required` keeps only original keys (activity is optional).
    assert.deepEqual(writeSchema, {
      type: 'object',
      required: ['file_path', 'content'],
      properties: {
        file_path: { type: 'string' },
        content: { type: 'string' },
        activity: EXPECTED_ACTIVITY_PROPERTY,
      },
    })
    assert.notEqual(
      writeSchema.required,
      (writeTool.parameters as { required?: string[] }).required,
      'write required array must be cloned, not aliased to source',
    )

    // Pin exact emitted schema for edit: `required` keeps only original keys (activity & replace_all optional).
    assert.deepEqual(editSchema, {
      type: 'object',
      required: ['file_path', 'old_string', 'new_string'],
      properties: {
        file_path: { type: 'string' },
        old_string: { type: 'string' },
        new_string: { type: 'string' },
        replace_all: { type: 'boolean' },
        activity: EXPECTED_ACTIVITY_PROPERTY,
      },
    })

    // Contrast with read: `activity` IS appended to `required`.
    assert.deepEqual(readSchema, {
      type: 'object',
      required: ['file_path', 'activity'],
      properties: {
        file_path: { type: 'string' },
        activity: EXPECTED_ACTIVITY_PROPERTY,
      },
    })

    // Explicit `required`-key normalization: empty `required: []` or absent `required`
    // is omitted when optional (matching dsh-tools defineTool / Draft-04 providers)
    // and never aliases the source array.
    const emptyReqSource = {
      type: 'object',
      required: [] as string[],
      properties: { note: { type: 'string' } },
    }
    const optionalFromEmpty = withActivityParameters(emptyReqSource as never, { required: false }) as Record<string, unknown>
    assert.equal(Object.hasOwn(optionalFromEmpty, 'required'), false, 'empty required array must be explicitly omitted')
    assert.deepEqual(optionalFromEmpty, {
      type: 'object',
      properties: {
        note: { type: 'string' },
        activity: EXPECTED_ACTIVITY_PROPERTY,
      },
    })
    assert.deepEqual(emptyReqSource.required, [], 'source required array must stay untouched')

    const optionalFromMissing = withActivityParameters(
      { type: 'object', properties: { note: { type: 'string' } } } as never,
      { required: false },
    ) as Record<string, unknown>
    assert.equal(Object.hasOwn(optionalFromMissing, 'required'), false)

    const requiredFromMissing = withActivityParameters(
      { type: 'object', properties: { note: { type: 'string' } } } as never,
      { required: true },
    ) as Record<string, unknown>
    assert.deepEqual(requiredFromMissing.required, ['activity'])
  } finally {
    await ctx.fiber.dispose()
  }
})

test('system prompts, profile, and docs do not claim write/edit activity is required', () => {
  const repository = join(dirname(fileURLToPath(import.meta.url)), '..', '..')
  const promptEn = readFileSync(join(repository, 'plugins/bot-runtime/prompts/system-prompt.md'), 'utf8')
  const promptZh = readFileSync(join(repository, 'plugins/bot-runtime/prompts/system-prompt.zh-CN.md'), 'utf8')
  const profileYml = readFileSync(join(repository, 'plugins/profile/phone.worker.cordis.patch.yml'), 'utf8')
  const activityEvidence = readFileSync(join(repository, 'spec/ui/v1/bot/ios/activity-evidence.md'), 'utf8')
  const activitySources = readFileSync(join(repository, 'plugins/bot-runtime/ACTIVITY-SOURCES.md'), 'utf8')

  const activityLines = (content: string) =>
    content.split('\n').filter(line => line.includes('`activity`'))

  // None of the system prompts or synced worker profile may claim `activity` is required ("必填").
  for (const [label, content] of [
    ['system-prompt.md', promptEn],
    ['system-prompt.zh-CN.md', promptZh],
    ['phone.worker.cordis.patch.yml', profileYml],
  ] as const) {
    const lines = activityLines(content)
    assert.ok(lines.length > 0, `${label} must mention \`activity\``)
    for (const line of lines) {
      assert.doesNotMatch(line, /必填/, `${label} must not claim \`activity\` is 必填: ${line}`)
      assert.doesNotMatch(line, /\brequired\b/i, `${label} must not claim \`activity\` is required: ${line}`)
    }
  }

  // Positive check: prompts explicitly describe write/edit activity as optional & recommended.
  assert.match(promptZh, /`write`、`edit` 时 `activity` 为可选，建议填写/)
  assert.match(profileYml, /`write`、`edit` 时 `activity` 为可选，建议填写/)
  assert.match(promptEn, /on `write` and `edit`, `activity` is optional and recommended/)

  // Spec & source inventory stay aligned with OPTIONAL_ACTIVITY_TOOLS.
  assert.doesNotMatch(activityEvidence, /###\s+Model-required/)
  assert.match(activityEvidence, /optional, recommended.*write.*edit/i)
  assert.match(activitySources, /\|\s*`write`\s*\|\s*optional, recommended `activity`（可选，建议填写）/)
  assert.match(activitySources, /\|\s*`edit`\s*\|\s*optional, recommended `activity`（可选，建议填写）/)
})
