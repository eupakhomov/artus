import { useEffect, useState } from 'react';
import { api, ApiError } from '../api/rest';

/** Settings → Orchestration (phase 27 track B): how many child sessions one parent may have. */
export default function OrchestrationSettingsPanel() {
  const [value, setValue] = useState('');
  const [saved, setSaved] = useState<number | null>(null);
  const [error, setError] = useState('');
  const [saving, setSaving] = useState(false);

  useEffect(() => {
    api.orchestrationSettings().then((s) => { setValue(String(s.maxChildren)); setSaved(s.maxChildren); })
      .catch((e) => setError(e instanceof ApiError ? e.message : String(e)));
  }, []);

  const save = async () => {
    setError('');
    setSaving(true);
    try {
      const next = await api.saveOrchestrationSettings({ maxChildren: Number(value) });
      setValue(String(next.maxChildren));
      setSaved(next.maxChildren);
    } catch (e) {
      setError(e instanceof ApiError ? e.message : String(e));
    } finally {
      setSaving(false);
    }
  };

  const small = { color: 'var(--muted)', fontSize: 'calc(12px * var(--font-scale))' } as const;
  return (
    <>
      <h3 className="settings-h">Orchestration</h3>
      <div style={{ ...small, marginBottom: 8 }}>
        How many child sessions one parent may have: the number of tasks in an aggregate's plan and, for an ordinary session,
        the lifetime limit of <code>spawn_child_session</code>. The number of sessions running at once is still capped by
        <code> ARTUS_MAX_SESSIONS</code> — a ready task simply waits for a free slot.
      </div>
      <div className="form-grid">
        <label>Max children</label>
        <div style={{ display: 'flex', gap: 6, alignItems: 'center' }}>
          <input type="number" min={1} max={12} style={{ width: 90 }} value={value} onChange={(e) => setValue(e.target.value)} />
          <span style={small}>1–12</span>
          <button className={`primary ${saving ? 'pulse' : ''}`} disabled={saving || value === '' || Number(value) === saved} onClick={() => void save()}>
            Save
          </button>
        </div>
        {error && <div className="error-text" style={{ gridColumn: '2 / -1' }}>{error}</div>}
      </div>
    </>
  );
}
