import { useCallback, useEffect, useState } from 'react';
import { api, ApiError } from '../api/rest';
import type { DockerSettings, DockerStatus } from '../protocol';

const lines = (v: string): string[] => v.split('\n').map((s) => s.trim()).filter(Boolean);

type Draft = Omit<DockerSettings, 'extraMounts' | 'envPassthrough' | 'envOverrides'> & {
  extraMounts: string; envPassthrough: string; envOverrides: string;
};

const toDraft = (s: DockerSettings): Draft => ({
  ...s, extraMounts: s.extraMounts.join('\n'), envPassthrough: s.envPassthrough.join('\n'), envOverrides: s.envOverrides.join('\n'),
});

/** Settings → Docker (phase 27 track A): run sessions in a container so `bypassPermissions` cannot reach the host. */
export default function DockerSettingsPanel() {
  const [draft, setDraft] = useState<Draft | null>(null);
  const [status, setStatus] = useState<DockerStatus | null>(null);
  const [error, setError] = useState('');
  const [saving, setSaving] = useState(false);
  const [checking, setChecking] = useState(false);

  const check = useCallback(async (image?: string) => {
    setChecking(true);
    try {
      setStatus(await api.dockerStatus(image));
    } catch {
      setStatus(null);
    } finally {
      setChecking(false);
    }
  }, []);

  useEffect(() => {
    api.dockerSettings().then((s) => { setDraft(toDraft(s)); void check(s.image); })
      .catch((e) => setError(e instanceof ApiError ? e.message : String(e)));
  }, [check]);

  if (!draft) {
    return <><h3 className="settings-h">Docker</h3>{error ? <div className="error-text">{error}</div> : null}</>;
  }

  const set = <K extends keyof Draft>(key: K, value: Draft[K]) => setDraft({ ...draft, [key]: value });
  const small = { color: 'var(--muted)', fontSize: 'calc(12px * var(--font-scale))' } as const;

  const save = async () => {
    setError('');
    setSaving(true);
    try {
      const saved = await api.saveDockerSettings({
        ...draft, extraMounts: lines(draft.extraMounts), envPassthrough: lines(draft.envPassthrough), envOverrides: lines(draft.envOverrides),
      });
      setDraft(toDraft(saved));
      void check(saved.image);
    } catch (e) {
      setError(e instanceof ApiError ? e.message : String(e));
    } finally {
      setSaving(false);
    }
  };

  return (
    <>
      <h3 className="settings-h">Docker</h3>
      <div style={{ ...small, marginBottom: 8 }}>
        A Docker session runs its sidecar and agent in a container: the worktree is the only writable project folder, the host home
        is not visible, and <code>bypassPermissions</code> stays inside the container. Chosen at creation and fixed for the session.
        Artus must listen on a non-loopback address (<code>--server.address=0.0.0.0</code>) so the container can reach it.
      </div>
      <div className="form-grid">
        <label>Status</label>
        <div style={{ ...small, display: 'flex', alignItems: 'center', gap: 8 }}>
          <span className={status !== null && !(status.available && status.imagePresent) ? 'error-text' : ''}
                style={status?.available && status.imagePresent ? { color: 'var(--green)' } : undefined}>
            {status === null ? 'unknown'
              : !status.available ? `Docker unavailable — ${status.error ?? 'no answer'}`
              : status.imagePresent ? `Docker ${status.version} · image ${status.image} found`
              : `Docker ${status.version} · image ${status.image} not found — run scripts/build-image.sh`}
          </span>
          <button className={checking ? 'pulse' : ''} disabled={checking} onClick={() => void check(draft.image)}>Recheck</button>
        </div>

        <label>Default</label>
        <label style={{ display: 'flex', alignItems: 'center', gap: 6, fontWeight: 'normal' }}>
          <input type="checkbox" checked={draft.defaultEnabled} onChange={(e) => set('defaultEnabled', e.target.checked)} />
          new sessions run in Docker unless the create dialog or template says otherwise
        </label>

        <label>Image</label>
        <input value={draft.image} onChange={(e) => set('image', e.target.value)}
               title="Build the default with scripts/build-image.sh; extend it FROM artus-session for a project toolchain" />

        <label>Home root</label>
        <input value={draft.homeRoot} placeholder="empty = ~/agentic-docker-home" onChange={(e) => set('homeRoot', e.target.value)}
               title="Each session gets its own CLI home here (never your real ~/.claude); removed when the session closes" />

        <label>Extra mounts</label>
        <textarea rows={2} value={draft.extraMounts} onChange={(e) => set('extraMounts', e.target.value)}
                  placeholder={'one per line: /host/path[:/container/path][:ro|rw]\n/home/me/.m2:/home/me/.m2'} />

        <label>Env passthrough</label>
        <textarea rows={3} value={draft.envPassthrough} onChange={(e) => set('envPassthrough', e.target.value)}
                  placeholder={"variable NAMES, one per line — values are read from Artus's own environment, never stored or logged\nINNER=HOST passes the host's HOST variable as INNER (one secret, another name)"} />

        <label>Env overrides</label>
        <textarea rows={2} value={draft.envOverrides} onChange={(e) => set('envOverrides', e.target.value)}
                  placeholder={'NAME=value for the container only (no secrets), e.g.\nANTHROPIC_BASE_URL=http://host.docker.internal:4000'} />

        <label>Network</label>
        <input value={draft.network} onChange={(e) => set('network', e.target.value)} title="docker run --network; open (bridge) by default" />
        <label>CPUs / memory</label>
        <div style={{ display: 'flex', gap: 6 }}>
          <input value={draft.cpus} placeholder="CPUs, e.g. 2" onChange={(e) => set('cpus', e.target.value)} />
          <input value={draft.memory} placeholder="memory, e.g. 4g" onChange={(e) => set('memory', e.target.value)} />
        </div>

        <label>System sessions</label>
        <label style={{ display: 'flex', alignItems: 'center', gap: 6, fontWeight: 'normal' }}>
          <input type="checkbox" checked={draft.systemSessions} onChange={(e) => set('systemSessions', e.target.checked)}
                 title="Applies from the next system turn; if Docker is unusable those turns fail with the reason, they never fall back to the host" />
          run the background system sessions (ticket import, reflection, commit/PR drafting, …) in Docker too — scratch folder only
        </label>
        {error && <div className="error-text full" style={{ gridColumn: '2 / -1' }}>{error}</div>}
        <div className="actions" style={{ gridColumn: '1 / -1' }}>
          <button className={`primary ${saving ? 'pulse' : ''}`} disabled={saving} onClick={() => void save()}>Save Docker settings</button>
        </div>
      </div>
    </>
  );
}
