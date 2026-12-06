import { describe, expect, it } from 'vitest';
import { claudeModelInfos } from '../src/models.js';

describe('claudeModelInfos', () => {
  it('derives tiers from the alias and drops the default row', () => {
    expect(claudeModelInfos([
      { value: 'default', displayName: 'Default (recommended)' },
      { value: 'haiku', displayName: 'Haiku' },
      { value: 'sonnet', displayName: 'Sonnet' },
      { value: 'opus', displayName: 'Opus' },
      { value: 'opus[1m]', displayName: 'Opus (1M context)' },
      { value: 'claude-fable-5-2', displayName: '' },
    ])).toEqual([
      { id: 'haiku', label: 'Haiku', tier: 'cheap' },
      { id: 'sonnet', label: 'Sonnet', tier: 'standard' },
      { id: 'opus', label: 'Opus', tier: 'premium' },
      { id: 'opus[1m]', label: 'Opus (1M context)', tier: 'extended' },
      { id: 'claude-fable-5-2', label: 'claude-fable-5-2', tier: 'standard' },
    ]);
  });
});
