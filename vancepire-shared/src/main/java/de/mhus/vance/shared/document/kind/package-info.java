/**
 * Typed in-memory models and codecs for the {@code kind: …} document
 * payloads — one class family per kind ({@code list}, {@code tree},
 * {@code records}, {@code sheet}, {@code mindmap}, {@code graph},
 * {@code data}, {@code chart}, {@code diagram}, {@code calendar},
 * {@code application}).
 * Each codec parses the on-disk body (markdown / JSON / YAML where
 * applicable) into a typed model and serialises it back round-trip
 * stable.
 *
 * <p>Server-side counterpart of the TypeScript codecs under
 * {@code packages/shared/src/kindCodecs/*Codec.ts} (records, sheet, list, tree) and {@code packages/vance-face/src/kindViews/*Codec.ts} (the rest). Same wire
 * format, same backward-compat rules — both sides must agree.
 *
 * <p>Specs (one per kind):
 * <ul>
 *   <li>{@code specification/public/doc-kind-items.md} — {@code kind: list}</li>
 *   <li>{@code specification/public/doc-kind-tree.md} — {@code kind: tree}</li>
 *   <li>{@code specification/public/doc-kind-records.md} — {@code kind: records}</li>
 *   <li>{@code specification/public/doc-kind-sheet.md} — {@code kind: sheet}</li>
 *   <li>{@code specification/public/doc-kind-mindmap.md} — {@code kind: mindmap}</li>
 *   <li>{@code specification/public/doc-kind-graph.md} — {@code kind: graph}</li>
 *   <li>{@code specification/public/doc-kind-chart.md} — {@code kind: chart}</li>
 *   <li>{@code specification/public/doc-kind-diagram.md} — {@code kind: diagram}</li>
 *   <li>{@code specification/doc-kind-calendar.md} — {@code kind: calendar}</li>
 *   <li>{@code specification/doc-kind-application.md} — {@code kind: application}</li>
 * </ul>
 *
 * <p>Hard rule: classes here are <strong>service-free</strong> — pure
 * data + parsing utilities, no Spring beans, no MongoDB, no
 * {@link de.mhus.vance.shared.document.DocumentService} dependency.
 * That keeps them callable from anywhere in the server stack
 * (HTTP layer, scheduled jobs, future CLI tools) without dragging
 * the wider Spring context along.
 */
@NullMarked
package de.mhus.vance.shared.document.kind;

import org.jspecify.annotations.NullMarked;
