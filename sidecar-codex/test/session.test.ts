import { describe, expect, it } from 'vitest';
import { isMissingRollout, sandboxPolicyFor } from '../src/session.js';

describe('sandboxPolicyFor (docs/plan/phase-11-monorepo.md Step 4)', () => {
  it('carries the configured writable root through to workspaceWrite.writableRoots', () => {
    const policy = sandboxPolicyFor('default', '/work/session1');

    expect(policy).toEqual({
      type: 'workspaceWrite',
      writableRoots: ['/work/session1'],
      networkAccess: false,
      excludeTmpdirEnvVar: false,
      excludeSlashTmp: false,
    });
  });

  it('reflects a different writable root than the previous call, proving the value is threaded through, not hardcoded', () => {
    // a monorepo session's writableRoot is the worktree root, distinct from its cwd (the service
    // subfolder) — sandboxPolicyFor itself is agnostic to that, it just carries whatever it's given
    const policy = sandboxPolicyFor('default', '/work/session2') as { writableRoots: string[] };

    expect(policy.writableRoots).toEqual(['/work/session2']);
  });

  it('ignores the writable root for bypassPermissions, same as before this phase', () => {
    const policy = sandboxPolicyFor('bypassPermissions', '/work/session1');

    expect(policy).toEqual({ type: 'dangerFullAccess' });
  });
});

describe('isMissingRollout (found live in phase 27: resuming a thread that never ran a turn)', () => {
  it('recognises the app-server error for a thread without a rollout', () => {
    expect(isMissingRollout(new Error('{"code":-32600,"message":"no rollout found for thread id 01a2"}'))).toBe(true);
  });
  it('leaves every other failure alone', () => {
    expect(isMissingRollout(new Error('{"code":-32600,"message":"model not found"}'))).toBe(false);
    expect(isMissingRollout('no rollout found')).toBe(false);
  });
});
