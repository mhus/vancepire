import { beforeEach, describe, it, expect, vi } from 'vitest';
import type { Component } from 'vue';

// resolveBinding stores view components but never renders them here, so stub the
// eagerly-imported SFCs — keeps their (heavy) dependency graphs out of the test.
// The defineAsyncComponent(() => import(...)) views never fire in resolveBinding,
// so they need no mock. Codecs are pure TS and load for real via the `@` alias.
vi.mock('@/kindViews/ListView.vue', () => ({ default: {} }));
vi.mock('@/kindViews/TreeView.vue', () => ({ default: {} }));
vi.mock('@/kindViews/RecordsView.vue', () => ({ default: {} }));
vi.mock('@/kindViews/SheetView.vue', () => ({ default: {} }));
vi.mock('@/kindViews/MindmapView.vue', () => ({ default: {} }));

import { registerKind } from '@vance/kind-registry';
import { registerBuiltInKinds } from '@/document/builtInKinds';
import { resolveBinding } from './docTypeRegistry';
import type { CortexDocument } from './types';

const CMP = {} as Component;

function doc(p: { kind?: string | null; mimeType?: string | null; app?: string }): CortexDocument {
  return {
    kind: p.kind ?? null,
    mimeType: p.mimeType ?? null,
    path: 'doc.txt', // real CortexDocument always has a path (hand-rolled image match reads it)
    headers: p.app ? { app: p.app } : {},
  } as unknown as CortexDocument;
}

// resolveBinding reads the shared globalThis kind-registry — reset per test.
beforeEach(() => {
  (globalThis as Record<string, unknown>).__VANCE_KIND_REGISTRY__ = undefined;
});

describe('resolveBinding — cortex document → renderer dispatch', () => {
  it('a registered kind whose matcher accepts and has a view wins via resolveKindFor', () => {
    registerKind({ id: 'x', matches: (k) => k === 'xkind', view: CMP, serialize: () => '' });
    const b = resolveBinding(doc({ kind: 'xkind', mimeType: 'text/plain' }));
    expect(b.id).toBe('kind-registry:x');
    expect(b.mode).toBe('kind-registry');
    expect(b.editLocation).toBe('client-memory');
  });

  it('a registered kind with only codePreview (no view) does NOT take the kind-registry path', () => {
    registerKind({ id: 'y', matches: (k) => k === 'ykind', codePreview: CMP });
    const b = resolveBinding(doc({ kind: 'ykind', mimeType: 'text/plain' }));
    expect(b.mode).not.toBe('kind-registry');
  });

  it('a locked age document dispatches to the built-in age view (read-only)', () => {
    registerBuiltInKinds();
    const b = resolveBinding(doc({ kind: 'age', mimeType: 'application/age+armored' }));
    expect(b.id).toBe('kind-registry:age');
    expect(b.mode).toBe('kind-registry');
    // No serialize — the body is ciphertext, nothing here is editable.
    expect(b.editLocation).toBe('server-side');
  });

  it('an age document recognised by mime alone (kind never stamped) also dispatches to age', () => {
    registerBuiltInKinds();
    const b = resolveBinding(doc({ kind: null, mimeType: 'application/age+armored' }));
    expect(b.id).toBe('kind-registry:age');
  });

  it('an unlocked age tab carries inner kind/mime — normal dispatch, not the age view', () => {
    registerBuiltInKinds();
    const b = resolveBinding(doc({ kind: null, mimeType: 'text/markdown' }));
    // The inner markdown resolves to the catch-all code binding with the
    // codePreview toggle — the age markers are gone from the view model.
    expect(b.id).toBe('code');
    expect(b.mode).toBe('code');
  });
});
