import { describe, it, expect } from 'vitest';

import { parseVanceUri, referrerDirOf, VanceUriParseError } from './parseVanceUri';

const opts = (referrerDir?: string) => ({ text: 'x', imageStyle: false, referrerDir });

/**
 * The scheme is a marker, not a mode — the slashes decide where a
 * reference lands, exactly as `DocumentRefResolver` does on the server.
 * These pin the three forms against each other, because the failure mode
 * is silent: a reference that resolves to the wrong document renders
 * something, and it looks like success.
 */
describe('parseVanceUri — where a reference lands', () => {
  it('resolves the rootless form against the referrer folder', () => {
    const ref = parseVanceUri('vance:analysis.yaml', opts('library/demo'));

    expect(ref.path).toBe('library/demo/analysis.yaml');
    expect(ref.project).toBeUndefined();
  });

  it('resolves the rootless form at the root when no document is declared', () => {
    // Chat, inbox, search hits: the text belongs to no document, so there
    // is nothing for a relative reference to be relative to.
    expect(parseVanceUri('vance:analysis.yaml', opts()).path).toBe('analysis.yaml');
  });

  it('ignores the referrer for the rooted form', () => {
    expect(parseVanceUri('vance:/a/b.yaml', opts('library/demo')).path).toBe('a/b.yaml');
  });

  it('ignores the referrer for a cross-project reference', () => {
    // Its base is the other project's root — a folder in this project has
    // no meaning over there.
    const ref = parseVanceUri('vance://other/a/b.yaml', opts('library/demo'));

    expect(ref.project).toBe('other');
    expect(ref.path).toBe('a/b.yaml');
  });

  it('collapses .. against the referrer folder', () => {
    expect(parseVanceUri('vance:../sibling/x.md', opts('docs/sub')).path)
      .toBe('docs/sibling/x.md');
  });

  it('refuses a reference that climbs above the project root', () => {
    // Clamping would hand back a different document without saying so.
    expect(() => parseVanceUri('vance:../../x.md', opts('docs'))).toThrow(VanceUriParseError);
  });

  it('keeps the query on the relative form', () => {
    const ref = parseVanceUri('vance:analysis.yaml?kind=chart', opts('library/demo'));

    expect(ref.path).toBe('library/demo/analysis.yaml');
    expect(ref.kindHint).toBe('chart');
  });
});

describe('referrerDirOf', () => {
  it('drops the file name', () => {
    expect(referrerDirOf('library/demo/report.md')).toBe('library/demo');
  });

  it('is empty for a document at the project root', () => {
    expect(referrerDirOf('report.md')).toBe('');
  });

  it('is empty for no document at all', () => {
    expect(referrerDirOf(null)).toBe('');
    expect(referrerDirOf(undefined)).toBe('');
  });

  it('tolerates a leading slash', () => {
    expect(referrerDirOf('/a/b.md')).toBe('a');
  });
});
