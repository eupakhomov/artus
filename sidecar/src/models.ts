import { query, type ModelInfo as SdkModelInfo, type SDKUserMessage } from '@anthropic-ai/claude-agent-sdk';
import type { ModelInfo } from './protocol.js';
import { log, writeEvent } from './stdio.js';

/**
 * The SDK's `supportedModels()` rows → protocol {@link ModelInfo}s. There is no hardcoded catalog any more: the backend
 * learns every model from this list (a startup probe, then every session). Tiers are derived from the alias/name —
 * `[1m]` = extended context, haiku = cheap, opus = premium, anything else standard — and the SDK's own `default` row
 * (the account's default, not a model) is left out.
 */
export function claudeModelInfos(models: Pick<SdkModelInfo, 'value' | 'displayName'>[]): ModelInfo[] {
  return models
    .filter((m) => m.value !== 'default')
    .map((m) => ({
      id: m.value,
      label: m.displayName || m.value,
      tier: m.value.includes('[1m]')
        ? ('extended' as const)
        : m.value.includes('haiku')
          ? ('cheap' as const)
          : m.value.includes('opus')
            ? ('premium' as const)
            : ('standard' as const),
    }));
}

/**
 * `--probe-models`: start the CLI without ever sending a prompt (no tokens), print one `models_available` line,
 * exit 0 — or exit 1 with the reason on stderr. The backend runs this once per provider at startup.
 */
export async function probeModels(cwd: string): Promise<never> {
  const abortController = new AbortController();
  // a prompt stream that never yields: the CLI starts and answers control requests, but no turn ever runs
  async function* never(): AsyncGenerator<SDKUserMessage> {
    await new Promise<void>((resolve) => abortController.signal.addEventListener('abort', () => resolve()));
  }
  const q = query({ prompt: never(), options: { cwd, abortController, settingSources: [] } });
  try {
    const list = claudeModelInfos(await q.supportedModels());
    if (list.length === 0) throw new Error('the CLI reported no models');
    writeEvent({ type: 'models_available', models: list });
    abortController.abort();
    q.close();
    process.exit(0);
  } catch (e) {
    log(`model probe failed: ${String(e)}`);
    abortController.abort();
    q.close();
    process.exit(1);
  }
}
