import type { ModelInfo } from './protocol.js';
import { CodexRpc } from './rpc.js';
import { log, writeEvent } from './stdio.js';

/** The fields of `codex app-server`'s `Model` (v2 `model/list`) this adapter uses. */
export interface CodexModel {
  id: string;
  model?: string;
  displayName?: string;
  description?: string;
  hidden?: boolean;
  isDefault?: boolean;
}

/**
 * `model/list` rows → protocol {@link ModelInfo}s. Codex reports no tiers, so they are read from its own description
 * (decided 2026-12-06): one mentioning "simple", "easier" or "affordable" is cheap, "complex" premium, anything else standard (case-insensitive).
 * Codex's default comes first, otherwise its own order (newest first), so a tier lookup picks the default or the
 * newest model of that tier. Models Codex hides from its own picker are kept (a session may still name one) but marked
 * `hidden`.
 */
export function codexModelInfos(models: CodexModel[]): ModelInfo[] {
  const ordered = [...models].sort((a, b) => Number(!!b.isDefault) - Number(!!a.isDefault));
  return ordered.map((m) => {
    const id = m.model || m.id;
    const info: ModelInfo = { id, label: m.displayName || id, tier: codexTier(m.description) };
    if (m.hidden) info.hidden = true;
    return info;
  });
}

export function codexTier(description: string | undefined): ModelInfo['tier'] {
  const d = (description ?? '').toLowerCase();
  if (['simple', 'easier', 'affordable'].some((w) => d.includes(w))) return 'cheap';
  if (d.includes('complex')) return 'premium';
  return 'standard';
}

/** Every model the app-server knows, hidden ones included, following `nextCursor`. */
export async function listCodexModels(rpc: CodexRpc): Promise<ModelInfo[]> {
  const all: CodexModel[] = [];
  let cursor: string | null = null;
  for (let page = 0; page < 20; page++) {
    const res: { data: CodexModel[]; nextCursor: string | null } = await rpc.call('model/list', { includeHidden: true, cursor });
    all.push(...(res.data ?? []));
    cursor = res.nextCursor ?? null;
    if (!cursor) break;
  }
  return codexModelInfos(all);
}

/**
 * `--probe-models`: start `codex app-server`, ask `model/list`, print one `models_available` line, exit 0 — or exit 1
 * with the reason on stderr. No thread is started, so nothing is sent to a model. The backend runs this at startup.
 */
export async function probeModels(codexBin = 'codex'): Promise<never> {
  const rpc = new CodexRpc(codexBin, ['app-server']);
  let code = 1;
  try {
    await rpc.call('initialize', { clientInfo: { name: 'artus-sidecar-codex', title: 'Artus', version: '0.1.0' }, capabilities: null });
    const list = await listCodexModels(rpc);
    if (list.length === 0) throw new Error('codex app-server reported no models');
    writeEvent({ type: 'models_available', models: list });
    code = 0;
  } catch (e) {
    log(`model probe failed: ${String(e)}`);
  }
  rpc.child.kill();
  process.exit(code);
}
