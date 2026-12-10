// SPDX-License-Identifier: MIT
/**
 * BUG-IOS-313 regression: phone.worker.cordis.patch.yml must forward the
 * selected provider's `models` (especially `imageInput`) from
 * `PDSH_MODEL_PROVIDER_JSON` to `llm-deepseek` so custom model IDs such as
 * `deepseek-v4.1-flash-1017` declare `inputModalities: ['text', 'image']`
 * and pass `@deepseek-ai/dsh-llm-deepseek`'s real schema validation, while
 * official `api.deepseek.com` with no custom model overrides returns `undefined`
 * and built-in `inputModalities` survive when `imageInput` is omitted.
 */
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { test } from 'node:test'
import { resolveAdapterOptions } from '@deepseek-ai/dsh-llm-deepseek'

const repository = join(dirname(fileURLToPath(import.meta.url)), '..', '..')
const yaml = createRequire(import.meta.url)('js-yaml') as {
  readonly Type: new (tag: string, options: {
    kind: string
    construct: (value: unknown) => unknown
  }) => unknown
  readonly DEFAULT_SCHEMA: { extend(types: unknown[]): unknown }
  load(text: string, options: { schema: unknown }): unknown
}

interface PatchRow {
  readonly id?: string
  readonly config?: { readonly models?: unknown }
  readonly insert?: readonly PatchRow[]
  readonly plugins?: readonly PatchRow[]
}

function loadPatch(filename: string): PatchRow[] {
  const jsType = new yaml.Type('!js', { kind: 'scalar', construct: value => String(value) })
  const schema = yaml.DEFAULT_SCHEMA.extend([jsType])
  const text = readFileSync(filename, 'utf8')
  return yaml.load(text.replace(/!!js/g, '!js'), { schema }) as PatchRow[]
}

function evalLlmDeepSeekModels(envValue: string | undefined): unknown {
  const filename = join(repository, 'plugins/profile/phone.worker.cordis.patch.yml')
  const row = loadPatch(filename).find(candidate => candidate.id === 'llm-deepseek')
  assert.ok(row, 'phone.worker.cordis.patch.yml must configure llm-deepseek')
  const expression = row.config?.models
  assert.equal(typeof expression, 'string', 'llm-deepseek config.models must be a !!js expression')

  const previous = process.env.PDSH_MODEL_PROVIDER_JSON
  if (envValue === undefined) delete process.env.PDSH_MODEL_PROVIDER_JSON
  else process.env.PDSH_MODEL_PROVIDER_JSON = envValue
  try {
    return new Function(`return (${String(expression)})`)()
  } finally {
    if (previous === undefined) delete process.env.PDSH_MODEL_PROVIDER_JSON
    else process.env.PDSH_MODEL_PROVIDER_JSON = previous
  }
}

test('llm-deepseek models maps custom image-capable models to inputModalities text+image', () => {
  const providerDoc = JSON.stringify({
    version: 1,
    selectedId: 'maas',
    providers: [
      {
        id: 'maas',
        displayName: 'CompatMaaS',
        baseURL: 'https://maas.example.com',
        model: 'deepseek-v4.1-flash-1017',
        models: [
          {
            id: 'deepseek-v4.1-flash-1017',
            name: 'DeepSeek Flash 1017',
            contextWindow: 131072,
            maxTokens: 16384,
            textInput: true,
            imageInput: true,
          },
          {
            id: 'text-only-helper',
            textInput: true,
            imageInput: false,
          },
        ],
      },
    ],
  })

  const rawModels = evalLlmDeepSeekModels(providerDoc) as Array<Record<string, unknown>>
  assert.ok(Array.isArray(rawModels), 'expected models array')

  // Validate against the real @deepseek-ai/dsh-llm-deepseek resolver.
  const resolved = resolveAdapterOptions({
    baseURL: 'https://maas.example.com',
    models: rawModels as never,
  })

  const flash1017 = resolved.models.find(model => model.id === 'deepseek-v4.1-flash-1017')
  assert.ok(flash1017, 'custom model must be present in resolved llm-deepseek catalog')
  assert.deepEqual(flash1017.inputModalities, ['text', 'image'])
  assert.equal(flash1017.name, 'DeepSeek Flash 1017')
  assert.equal(flash1017.contextWindow, 131072)
  assert.equal(flash1017.maxTokens, 16384)

  const textOnly = resolved.models.find(model => model.id === 'text-only-helper')
  assert.ok(textOnly)
  assert.deepEqual(textOnly.inputModalities, ['text'])

  // Built-in official defaults remain intact alongside custom models.
  const builtInFlash = resolved.models.find(model => model.id === 'deepseek-flash')
  assert.ok(builtInFlash)
  assert.deepEqual(builtInFlash.inputModalities, ['text', 'image'])
  assert.equal(builtInFlash.systemPromptUpdate, 'in-history')
})

test('llm-deepseek keeps undefined on official api.deepseek.com without custom models and preserves built-in modalities when imageInput is omitted', () => {
  const officialNoModels = JSON.stringify({
    version: 1,
    selectedId: 'deepseek',
    providers: [
      {
        id: 'deepseek',
        displayName: 'DeepSeek',
        baseURL: 'https://api.deepseek.com/anthropic',
        model: 'deepseek-flash',
      },
    ],
  })
  assert.equal(
    evalLlmDeepSeekModels(officialNoModels),
    undefined,
    'official endpoint with omitted models must keep built-in catalog (undefined)',
  )

  const omittedImageInput = JSON.stringify({
    version: 1,
    selectedId: 'maas',
    providers: [
      {
        id: 'maas',
        displayName: 'CompatMaaS',
        baseURL: 'https://maas.example.com/v1',
        model: 'deepseek-flash',
        models: [
          {
            id: 'deepseek-flash',
            name: 'DeepSeek Flash Custom Label',
          },
        ],
      },
    ],
  })
  const merged = evalLlmDeepSeekModels(omittedImageInput) as Array<Record<string, unknown>>
  assert.ok(Array.isArray(merged))
  const resolved = resolveAdapterOptions({
    baseURL: 'https://maas.example.com/v1',
    models: merged as never,
  })
  const flash = resolved.models.find(model => model.id === 'deepseek-flash')
  assert.ok(flash)
  assert.deepEqual(
    flash.inputModalities,
    ['text', 'image'],
    'built-in inputModalities must be preserved unless imageInput is explicitly false',
  )
  assert.equal(flash.name, 'DeepSeek Flash Custom Label')

  // Explicit imageInput: false still disables image modality on deepseek-flash.
  const explicitFalse = JSON.stringify({
    version: 1,
    selectedId: 'maas',
    providers: [
      {
        id: 'maas',
        displayName: 'CompatMaaS',
        baseURL: 'https://maas.example.com/v1',
        model: 'deepseek-flash',
        models: [
          {
            id: 'deepseek-flash',
            textInput: true,
            imageInput: false,
          },
        ],
      },
    ],
  })
  const disabledRaw = evalLlmDeepSeekModels(explicitFalse) as Array<Record<string, unknown>>
  const disabledResolved = resolveAdapterOptions({
    baseURL: 'https://maas.example.com/v1',
    models: disabledRaw as never,
  })
  const disabledFlash = disabledResolved.models.find(model => model.id === 'deepseek-flash')
  assert.ok(disabledFlash)
  assert.deepEqual(disabledFlash.inputModalities, ['text'])
})

test('llm-deepseek models falls back cleanly to undefined when env is missing or malformed', () => {
  for (const value of [undefined, '', '   ', '{not-json', '{"version":1,"providers":[]}']) {
    const result = evalLlmDeepSeekModels(value)
    assert.equal(result, undefined, `expected undefined for ${String(value)}`)
  }
  // Confirm resolveAdapterOptions still succeeds with undefined models (uses DEFAULT_MODELS).
  const resolved = resolveAdapterOptions({
    baseURL: 'https://api.deepseek.com/anthropic',
    models: undefined,
  })
  assert.ok(resolved.models.some(model => model.id === 'deepseek-flash' && model.inputModalities?.includes('image') === true))
})
