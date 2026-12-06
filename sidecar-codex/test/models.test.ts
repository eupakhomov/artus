import { describe, expect, it } from 'vitest';
import { codexModelInfos, codexTier } from '../src/models.js';

describe('codexModelInfos', () => {
  it('reads the tier from the description, puts the default first and keeps hidden models marked', () => {
    // descriptions recorded from codex-cli 0.174.0 (model/list, includeHidden)
    expect(codexModelInfos([
      { id: 'gpt-6.2-astra', displayName: 'GPT-6.2-Astra', description: 'Our most capable model for complex coding and professional work.' },
      { id: 'gpt-6.2-sol', displayName: 'GPT-6.2-Sol', description: 'Fast, go-to model for coding and everyday work.', isDefault: true },
      { id: 'gpt-5.6-luna', displayName: 'GPT-5.6-Luna', description: 'Legacy fast model for simpler tasks.' },
      { id: 'gpt-reserve', displayName: 'GPT-Reserve', hidden: true },
    ])).toEqual([
      { id: 'gpt-6.2-sol', label: 'GPT-6.2-Sol', tier: 'standard' },
      { id: 'gpt-6.2-astra', label: 'GPT-6.2-Astra', tier: 'premium' },
      { id: 'gpt-5.6-luna', label: 'GPT-5.6-Luna', tier: 'cheap' },
      { id: 'gpt-reserve', label: 'GPT-Reserve', tier: 'standard', hidden: true },
    ]);
  });

  it('matches case-insensitively and defaults to standard', () => {
    expect(codexTier('For SIMPLE chores')).toBe('cheap');
    expect(codexTier('Complex work')).toBe('premium');
    expect(codexTier('Fast and affordable model for easier tasks.')).toBe('cheap');
    expect(codexTier('An EASIER one')).toBe('cheap');
    expect(codexTier('Fast, go-to model for coding and everyday work.')).toBe('standard');
    expect(codexTier(undefined)).toBe('standard');
  });

  it('prefers the model field and falls back to the id for a missing label', () => {
    expect(codexModelInfos([{ id: 'preset', model: 'x' }])).toEqual([{ id: 'x', label: 'x', tier: 'standard' }]);
  });
});
