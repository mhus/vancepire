<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import { brainFetch, brainFetchBlob } from '@vance/shared';
import { VButton, VIconButton } from '@/components';
import type {
  SheetCell,
  SheetColumn,
  SheetComputed,
  SheetComputedValue,
  SheetDocument,
} from '@vance/shared';
import {
  columnIndexFromLetter, columnLetterFromIndex, normalizeBorders, parseSheet,
} from '@vance/shared';

/**
 * Editor for `kind: sheet` documents. HTML grid with A1 cell
 * addresses. Sparse model — only cells with data or formatting are
 * kept; the editor renders an N×M grid driven by `schema` (columns)
 * and `rows`. Click a cell to edit, Tab/Enter to navigate, Esc to
 * cancel. Side-panel exposes color and background per cell.
 *
 * Spec: `specification/public/doc-kind-sheet.md`.
 */
defineOptions({ name: 'SheetView' });

const props = defineProps<{
  doc: SheetDocument;
  /** Document identity for server-side recalc (`/sheet/calc`). Passed by
   *  the Cortex shell; absent in embed/documents — recalc is then
   *  disabled and cells render the last persisted `$computed` overlay. */
  projectId?: string;
  docPath?: string;
}>();
const emit = defineEmits<{
  (event: 'update:doc', doc: SheetDocument): void;
}>();

const { t } = useI18n();

const DEFAULT_COLS = ['A', 'B', 'C'];
const DEFAULT_ROWS = 5;

// ── Local source-of-truth ──────────────────────────────────────────

const localCells = ref<SheetCell[]>(cloneCells(props.doc.cells));
const localSchema = ref<string[]>(deriveSchema(props.doc.schema, props.doc.cells));
const localRows = ref<number>(deriveRows(props.doc.rows, props.doc.cells));

watch(
  () => props.doc.cells,
  (next) => {
    localCells.value = cloneCells(next);
    localSchema.value = deriveSchema(props.doc.schema, next);
    localRows.value = deriveRows(props.doc.rows, next);
  },
  { deep: true },
);
watch(() => props.doc.schema, (next) => {
  localSchema.value = deriveSchema(next, localCells.value);
}, { deep: true });
watch(() => props.doc.rows, (next) => {
  localRows.value = deriveRows(next, localCells.value);
});

const localColumns = ref<Record<string, SheetColumn>>(cloneColumns(props.doc.columns));
watch(() => props.doc.columns, (next) => {
  localColumns.value = cloneColumns(next);
}, { deep: true });

function cloneColumns(src: Record<string, SheetColumn> | undefined): Record<string, SheetColumn> {
  const out: Record<string, SheetColumn> = {};
  for (const [k, v] of Object.entries(src ?? {})) out[k] = { ...v };
  return out;
}

const localRowHeights = ref<Record<string, number>>({ ...(props.doc.rowHeights ?? {}) });
watch(() => props.doc.rowHeights, (next) => {
  localRowHeights.value = { ...(next ?? {}) };
}, { deep: true });

const localRowBorders = ref<Record<string, string>>({ ...(props.doc.rowBorders ?? {}) });
watch(() => props.doc.rowBorders, (next) => {
  localRowBorders.value = { ...(next ?? {}) };
}, { deep: true });

function cloneCells(src: SheetCell[]): SheetCell[] {
  return src.map((c) => ({
    field: c.field,
    data: c.data,
    color: c.color,
    background: c.background,
    bold: c.bold,
    italic: c.italic,
    align: c.align,
    numberFormat: c.numberFormat,
    borders: c.borders,
    extra: { ...c.extra },
  }));
}

/** If the doc has an explicit schema, use it (uppercased). Otherwise
 *  derive from the highest column-letter referenced in cells, plus
 *  the default A-C buffer. Always returns at least the defaults so
 *  the empty-sheet case shows something. */
function deriveSchema(explicit: string[], cells: SheetCell[]): string[] {
  if (explicit.length > 0) return [...explicit];
  let maxIdx = 0;
  for (const c of cells) {
    const m = /^([A-Z]+)/.exec(c.field);
    if (!m) continue;
    const idx = columnIndexFromLetter(m[1]);
    if (idx > maxIdx) maxIdx = idx;
  }
  const total = Math.max(maxIdx, DEFAULT_COLS.length);
  const out: string[] = [];
  for (let i = 1; i <= total; i++) out.push(columnLetterFromIndex(i));
  return out;
}

function deriveRows(explicit: number | null, cells: SheetCell[]): number {
  if (explicit != null) return explicit;
  let maxRow = 0;
  for (const c of cells) {
    const m = /[A-Z]+([0-9]+)$/.exec(c.field);
    if (!m) continue;
    const r = parseInt(m[1], 10);
    if (r > maxRow) maxRow = r;
  }
  return Math.max(maxRow, DEFAULT_ROWS);
}

// ── Cell lookup ────────────────────────────────────────────────────

const cellsByAddress = computed<Map<string, SheetCell>>(() => {
  const m = new Map<string, SheetCell>();
  for (const c of localCells.value) m.set(c.field, c);
  return m;
});

function getCell(addr: string): SheetCell | undefined {
  return cellsByAddress.value.get(addr);
}

function getValue(addr: string): string {
  return getCell(addr)?.data ?? '';
}

// ── Selection / Edit ───────────────────────────────────────────────

const selectedAddr = ref<string | null>(null);
// The opposite corner of a rectangular multi-cell selection. null = the
// selection is just the single `selectedAddr`.
const selectionFocus = ref<string | null>(null);
const selecting = ref(false); // true while drag-selecting
const selectedColumn = ref<string | null>(null);
const selectedRow = ref<number | null>(null);
const editingAddr = ref<string | null>(null);
const editBuffer = ref('');
const inputRefs = ref<Map<string, HTMLInputElement>>(new Map());

function registerInput(addr: string, el: Element | null): void {
  if (el) inputRefs.value.set(addr, el as HTMLInputElement);
  else inputRefs.value.delete(addr);
}

function startEdit(addr: string, initial?: string): void {
  selectedAddr.value = addr;
  selectionFocus.value = null;
  selectedColumn.value = null;
  selectedRow.value = null;
  editingAddr.value = addr;
  editBuffer.value = initial !== undefined ? initial : getValue(addr);
  void nextTick(() => {
    const el = inputRefs.value.get(addr);
    if (el) {
      el.focus();
      el.setSelectionRange(el.value.length, el.value.length);
    }
  });
}

function cancelEdit(): void {
  const addr = editingAddr.value;
  editingAddr.value = null;
  editBuffer.value = '';
  // Return focus to the cell button so arrow-key navigation resumes
  // (onCellKeydown only fires while the button — not the input — holds focus).
  if (addr) focusCell(addr);
}

function commitEdit(): void {
  if (!editingAddr.value) return;
  const addr = editingAddr.value;
  const value = editBuffer.value;
  upsertCell(addr, { data: value });
  editingAddr.value = null;
  editBuffer.value = '';
  scheduleRecalc();
}

function upsertCell(addr: string, patch: Partial<SheetCell>): void {
  const idx = localCells.value.findIndex((c) => c.field === addr);
  if (idx >= 0) {
    const merged: SheetCell = { ...localCells.value[idx], ...patch, field: addr };
    if (cellShouldBeDropped(merged)) {
      localCells.value = localCells.value.filter((c) => c.field !== addr);
    } else {
      localCells.value = localCells.value.map((c, i) => i === idx ? merged : c);
    }
  } else {
    const fresh: SheetCell = {
      field: addr, data: '', extra: {}, ...patch,
    };
    if (!cellShouldBeDropped(fresh)) {
      localCells.value = [...localCells.value, fresh];
    }
  }
  emitDoc();
}

/** A cell with empty `data`, no color, no background, and no extras
 *  carries no information — drop it from the sparse store. Round-trip
 *  with the codec stays stable because the codec wouldn't have
 *  emitted such a cell either. */
function cellShouldBeDropped(c: SheetCell): boolean {
  return c.data === ''
    && c.color === undefined
    && c.background === undefined
    && !c.bold
    && !c.italic
    && c.align === undefined
    && c.numberFormat === undefined
    && c.borders === undefined
    && Object.keys(c.extra).length === 0;
}

function emitDoc(): void {
  emit('update:doc', {
    kind: props.doc.kind || 'sheet',
    schema: [...localSchema.value],
    rows: localRows.value,
    cells: localCells.value,
    columns: { ...localColumns.value },
    rowHeights: { ...localRowHeights.value },
    rowBorders: { ...localRowBorders.value },
    extra: props.doc.extra,
  });
}

// ── Rectangular multi-cell selection ──────────────────────────────

/** Locate an address by its column POSITION in the visible schema (so
 *  gaps in `schema` work) and its row number. */
function cellPos(addr: string): { pos: number; row: number } | null {
  const m = /^([A-Z]+)([0-9]+)$/.exec(addr);
  if (!m) return null;
  const pos = localSchema.value.indexOf(m[1]);
  if (pos < 0) return null;
  return { pos, row: parseInt(m[2], 10) };
}

const selectionRect = computed(() => {
  const a = selectedAddr.value ? cellPos(selectedAddr.value) : null;
  if (!a) return null;
  const b = (selectionFocus.value ? cellPos(selectionFocus.value) : null) ?? a;
  return {
    minPos: Math.min(a.pos, b.pos), maxPos: Math.max(a.pos, b.pos),
    minRow: Math.min(a.row, b.row), maxRow: Math.max(a.row, b.row),
  };
});

function isSelected(addr: string): boolean {
  const r = selectionRect.value;
  const p = cellPos(addr);
  if (!r || !p) return false;
  return p.pos >= r.minPos && p.pos <= r.maxPos && p.row >= r.minRow && p.row <= r.maxRow;
}

/** All addresses inside the current selection rectangle, clamped to the
 *  visible schema columns and row count. */
const selectedAddresses = computed<string[]>(() => {
  const r = selectionRect.value;
  if (!r) return [];
  const out: string[] = [];
  for (let pos = r.minPos; pos <= r.maxPos; pos++) {
    const col = localSchema.value[pos];
    if (!col) continue;
    for (let row = r.minRow; row <= Math.min(r.maxRow, localRows.value); row++) {
      out.push(col + row);
    }
  }
  return out;
});

const selectionCount = computed(() => selectedAddresses.value.length);

function onCellPointerDown(addr: string, ev: PointerEvent): void {
  if (ev.button !== 0 || editingAddr.value === addr) return;
  selectedColumn.value = null;
  selectedRow.value = null;
  if (ev.shiftKey && selectedAddr.value) {
    selectionFocus.value = addr; // extend the rectangle from the anchor
    return;
  }
  selectedAddr.value = addr;
  selectionFocus.value = null;
  selecting.value = true;
}

function onCellPointerEnter(addr: string): void {
  if (selecting.value) selectionFocus.value = addr;
}

function endSelecting(): void { selecting.value = false; }

// ── Keyboard navigation + clipboard ────────────────────────────────

const cellButtonRefs = ref<Map<string, HTMLButtonElement>>(new Map());
function registerCellButton(addr: string, el: Element | null): void {
  if (el) cellButtonRefs.value.set(addr, el as HTMLButtonElement);
  else cellButtonRefs.value.delete(addr);
}
function focusCell(addr: string): void {
  void nextTick(() => cellButtonRefs.value.get(addr)?.focus());
}

/** Move the single-cell selection in a direction (collapses any range). */
function moveSelection(dir: 'right' | 'left' | 'down' | 'up'): void {
  const cur = selectedAddr.value ?? (localSchema.value[0] ? localSchema.value[0] + '1' : null);
  if (!cur) return;
  const target = nextAddr(cur, dir);
  if (!target) return;
  selectedAddr.value = target;
  selectionFocus.value = null;
  selectedColumn.value = null;
  selectedRow.value = null;
  focusCell(target);
}

/** Extend the rectangular selection's focus corner in a direction (Shift+Arrow). */
function extendSelection(dir: 'right' | 'left' | 'down' | 'up'): void {
  const corner = selectionFocus.value ?? selectedAddr.value;
  if (!corner) return;
  const target = nextAddr(corner, dir);
  if (!target) return;
  selectionFocus.value = target;
  focusCell(target);
}

/** Clear the content of every selected cell (Delete/Backspace). */
function clearSelectionData(): void {
  applyToSelection({ data: '' });
  scheduleRecalc();
}

function onCellKeydown(e: KeyboardEvent, addr: string): void {
  if (editingAddr.value === addr) return; // the <input> handles editing keys
  const key = e.key;
  const meta = e.ctrlKey || e.metaKey;
  if (meta && (key === 'c' || key === 'C')) { e.preventDefault(); void copySelection(); return; }
  if (meta && (key === 'v' || key === 'V')) { e.preventDefault(); void pasteSelection(); return; }
  const dir: Record<string, 'right' | 'left' | 'down' | 'up'> = {
    ArrowRight: 'right', ArrowLeft: 'left', ArrowDown: 'down', ArrowUp: 'up',
  };
  if (dir[key]) {
    e.preventDefault();
    if (e.shiftKey) extendSelection(dir[key]);
    else moveSelection(dir[key]);
    return;
  }
  if (key === 'Enter') { e.preventDefault(); moveSelection(e.shiftKey ? 'up' : 'down'); return; }
  if (key === 'Tab') { e.preventDefault(); moveSelection(e.shiftKey ? 'left' : 'right'); return; }
  if (key === 'Delete' || key === 'Backspace') { e.preventDefault(); clearSelectionData(); return; }
  // A printable character starts editing with that character (Excel-style).
  if (key.length === 1 && !meta && !e.altKey) { e.preventDefault(); startEdit(addr, key); }
}

async function copySelection(): Promise<void> {
  const r = selectionRect.value;
  if (!r) return;
  const lines: string[] = [];
  for (let row = r.minRow; row <= Math.min(r.maxRow, localRows.value); row++) {
    const cells: string[] = [];
    for (let pos = r.minPos; pos <= r.maxPos; pos++) {
      const col = localSchema.value[pos];
      cells.push(col ? getValue(col + row) : '');
    }
    lines.push(cells.join('\t'));
  }
  try {
    await navigator.clipboard.writeText(lines.join('\n'));
  } catch {
    // clipboard unavailable — ignore
  }
}

async function pasteSelection(): Promise<void> {
  const start = selectedAddr.value;
  if (!start) return;
  const sp = cellPos(start);
  if (!sp) return;
  let text: string;
  try {
    text = await navigator.clipboard.readText();
  } catch {
    return;
  }
  if (!text) return;
  const grid = text.replace(/\r\n/g, '\n').replace(/\n$/, '').split('\n').map((l) => l.split('\t'));
  // Grow schema / rows to fit the paste.
  const needCols = sp.pos + Math.max(...grid.map((g) => g.length));
  while (localSchema.value.length < needCols) {
    localSchema.value = [...localSchema.value, columnLetterFromIndex(localSchema.value.length + 1)];
  }
  const needRows = sp.row - 1 + grid.length;
  if (localRows.value < needRows) localRows.value = needRows;
  // Batch-write the cells.
  const cells = [...localCells.value];
  const byField = new Map<string, number>();
  cells.forEach((c, i) => byField.set(c.field, i));
  grid.forEach((cols, ri) => {
    cols.forEach((val, ci) => {
      const col = localSchema.value[sp.pos + ci];
      if (!col) return;
      const key = col + (sp.row + ri);
      const idx = byField.get(key);
      if (idx != null) cells[idx] = { ...cells[idx], data: val, field: key };
      else { cells.push({ field: key, data: val, extra: {} }); byField.set(key, cells.length - 1); }
    });
  });
  localCells.value = cells.filter((c) => !cellShouldBeDropped(c));
  emitDoc();
  scheduleRecalc();
}

// ── Navigation between cells ───────────────────────────────────────

function nextAddr(addr: string, dir: 'right' | 'left' | 'down' | 'up'): string | null {
  const m = /^([A-Z]+)([0-9]+)$/.exec(addr);
  if (!m) return null;
  const colIdx = columnIndexFromLetter(m[1]);
  const row = parseInt(m[2], 10);
  const cols = localSchema.value;
  const colsLen = cols.length;

  if (dir === 'right') {
    if (colIdx < colsLen) return cols[colIdx] + row;
    if (row < localRows.value) return cols[0] + (row + 1);
    return null;
  }
  if (dir === 'left') {
    if (colIdx > 1) return cols[colIdx - 2] + row;
    if (row > 1) return cols[colsLen - 1] + (row - 1);
    return null;
  }
  if (dir === 'down') {
    if (row < localRows.value) return cols[colIdx - 1] + (row + 1);
    return null;
  }
  if (dir === 'up') {
    if (row > 1) return cols[colIdx - 1] + (row - 1);
    return null;
  }
  return null;
}

function onEditKeydown(event: KeyboardEvent, addr: string): void {
  if (event.key === 'Enter') {
    event.preventDefault();
    commitEdit();
    // Commit and drop back into navigation mode on the cell below
    // (Excel-like) — Shift+Enter goes up. Arrow keys then navigate.
    const dir = event.shiftKey ? 'up' : 'down';
    if (dir === 'down' && !nextAddr(addr, 'down')) addRowAppend();
    void nextTick(() => {
      selectedAddr.value = addr;
      moveSelection(dir);
    });
    return;
  }
  if (event.key === 'Escape') {
    event.preventDefault();
    cancelEdit();
    return;
  }
  if (event.key === 'Tab') {
    event.preventDefault();
    commitEdit();
    // Commit and drop back into navigation mode on the next cell sideways.
    const dir = event.shiftKey ? 'left' : 'right';
    if (dir === 'right' && !nextAddr(addr, 'right')) addRowAppend();
    void nextTick(() => {
      selectedAddr.value = addr;
      moveSelection(dir);
    });
  }
}

// ── Toolbar actions ────────────────────────────────────────────────

function addColumnAppend(): void {
  const next = columnLetterFromIndex(localSchema.value.length + 1);
  // Skip already-used letters (sparse cells may reference columns
  // beyond the explicit schema; we want a real free letter).
  let letter = next;
  while (localSchema.value.includes(letter)) {
    letter = columnLetterFromIndex(columnIndexFromLetter(letter) + 1);
  }
  localSchema.value = [...localSchema.value, letter];
  emitDoc();
}

/** Insert an empty column at the given 1-based position, shifting the
 *  column at that index and everything to its right one letter over. */
function insertColumnAt(insertIdx: number): void {
  localCells.value = localCells.value.map((c) => {
    const m = /^([A-Z]+)([0-9]+)$/.exec(c.field);
    if (!m) return c;
    const ci = columnIndexFromLetter(m[1]);
    return ci >= insertIdx ? { ...c, field: columnLetterFromIndex(ci + 1) + m[2] } : c;
  });
  localSchema.value = [...localSchema.value, columnLetterFromIndex(localSchema.value.length + 1)];
  const newCols: Record<string, SheetColumn> = {};
  for (const [c, meta] of Object.entries(localColumns.value)) {
    const ci = columnIndexFromLetter(c);
    newCols[ci >= insertIdx ? columnLetterFromIndex(ci + 1) : c] = meta;
  }
  localColumns.value = newCols;
  selectedColumn.value = columnLetterFromIndex(insertIdx);
  selectedAddr.value = null;
  emitDoc();
}

/** Insert an empty column to the right of the active column (Excel-style);
 *  appends at the end when no column/cell is selected. */
function insertColumnRight(): void {
  const col = activeColumn.value;
  if (!col) { addColumnAppend(); return; }
  insertColumnAt(columnIndexFromLetter(col) + 1);
}

/** Insert an empty column to the left of the active column; appends at
 *  the end when no column/cell is selected. */
function insertColumnLeft(): void {
  const col = activeColumn.value;
  if (!col) { addColumnAppend(); return; }
  insertColumnAt(columnIndexFromLetter(col));
}

function addRowAppend(): void {
  localRows.value = localRows.value + 1;
  emitDoc();
}

/** Insert an empty row at the given 1-based position, shifting the row at
 *  that index and everything below it down by one. */
function insertRowAt(insertRow: number): void {
  localCells.value = localCells.value.map((c) => {
    const m = /^([A-Z]+)([0-9]+)$/.exec(c.field);
    if (!m) return c;
    const r = parseInt(m[2], 10);
    return r >= insertRow ? { ...c, field: m[1] + (r + 1) } : c;
  });
  localRows.value = localRows.value + 1;
  const shift = (obj: Record<string, unknown>) => {
    const out: Record<string, unknown> = {};
    for (const [k, v] of Object.entries(obj)) {
      const n = parseInt(k, 10);
      out[n >= insertRow ? String(n + 1) : k] = v;
    }
    return out;
  };
  localRowHeights.value = shift(localRowHeights.value) as Record<string, number>;
  localRowBorders.value = shift(localRowBorders.value) as Record<string, string>;
  selectedRow.value = insertRow;
  selectedAddr.value = null;
  emitDoc();
}

/** Insert an empty row below the active row (Excel-style); appends at the
 *  end when no row/cell is selected. */
function insertRowBelow(): void {
  const at = activeRow.value;
  if (at == null) { addRowAppend(); return; }
  insertRowAt(at + 1);
}

/** Insert an empty row above the active row; appends at the end when no
 *  row/cell is selected. */
function insertRowAbove(): void {
  const at = activeRow.value;
  if (at == null) { addRowAppend(); return; }
  insertRowAt(at);
}

function deleteSelectedRow(): void {
  const row = activeRow.value;
  if (row == null) return;
  // Remove cells in this row and renumber cells below it.
  const survivors: SheetCell[] = [];
  for (const c of localCells.value) {
    const am = /^([A-Z]+)([0-9]+)$/.exec(c.field);
    if (!am) continue;
    const cellRow = parseInt(am[2], 10);
    if (cellRow === row) continue;
    if (cellRow > row) {
      survivors.push({ ...c, field: am[1] + (cellRow - 1) });
    } else {
      survivors.push(c);
    }
  }
  localCells.value = survivors;
  if (localRows.value > 1) localRows.value = localRows.value - 1;
  // Shift row heights: drop the removed row, renumber higher ones down.
  const newHeights: Record<string, number> = {};
  for (const [r, h] of Object.entries(localRowHeights.value)) {
    const idx = parseInt(r, 10);
    if (idx === row) continue;
    newHeights[idx > row ? String(idx - 1) : r] = h;
  }
  localRowHeights.value = newHeights;
  selectedAddr.value = null;
  cancelEdit();
  emitDoc();
}

function deleteSelectedColumn(): void {
  const col = activeColumn.value;
  if (!col) return;
  const colIdx = columnIndexFromLetter(col);
  if (localSchema.value.length <= 1) return; // keep at least one column
  // Drop the column from schema, drop matching cells, renumber
  // higher columns down by one letter so the visible layout stays
  // contiguous.
  const newSchema = localSchema.value.filter((c) => c !== col);
  const survivors: SheetCell[] = [];
  for (const c of localCells.value) {
    const am = /^([A-Z]+)([0-9]+)$/.exec(c.field);
    if (!am) continue;
    const cellColIdx = columnIndexFromLetter(am[1]);
    if (cellColIdx === colIdx) continue;
    if (cellColIdx > colIdx) {
      survivors.push({ ...c, field: columnLetterFromIndex(cellColIdx - 1) + am[2] });
    } else {
      survivors.push(c);
    }
  }
  localSchema.value = newSchema;
  localCells.value = survivors;
  // Shift column metadata: drop the removed column, renumber higher ones down.
  const newColumns: Record<string, SheetColumn> = {};
  for (const [c, meta] of Object.entries(localColumns.value)) {
    const idx = columnIndexFromLetter(c);
    if (idx === colIdx) continue;
    newColumns[idx > colIdx ? columnLetterFromIndex(idx - 1) : c] = meta;
  }
  localColumns.value = newColumns;
  selectedAddr.value = null;
  selectedColumn.value = null;
  cancelEdit();
  emitDoc();
}

// ── Column selection / resize / border ─────────────────────────────

/** The column a column-op targets: an explicit header selection, else
 *  the column of the selected cell. */
const activeColumn = computed<string | null>(() => {
  if (selectedColumn.value) return selectedColumn.value;
  if (selectedAddr.value) {
    const m = /^([A-Z]+)[0-9]+$/.exec(selectedAddr.value);
    if (m) return m[1];
  }
  return null;
});

function selectColumn(col: string): void {
  selectedColumn.value = col;
  selectedAddr.value = null;
  selectionFocus.value = null;
  selectedRow.value = null;
  cancelEdit();
}

const columnBorderLabel = computed<string>(() => {
  const col = activeColumn.value;
  const b = col ? localColumns.value[col]?.border : undefined;
  return b ?? '—';
});

// ── Row selection / border ─────────────────────────────────────────

/** The row a row-op targets: an explicit row-number selection, else the
 *  row of the selected cell. */
const activeRow = computed<number | null>(() => {
  if (selectedRow.value != null) return selectedRow.value;
  if (selectedAddr.value) {
    const m = /^[A-Z]+([0-9]+)$/.exec(selectedAddr.value);
    if (m) return parseInt(m[1], 10);
  }
  return null;
});

function selectRow(row: number): void {
  selectedRow.value = row;
  selectedAddr.value = null;
  selectionFocus.value = null;
  selectedColumn.value = null;
  cancelEdit();
}

const rowBorderLabel = computed<string>(() => {
  const row = activeRow.value;
  const b = row != null ? localRowBorders.value[String(row)] : undefined;
  return b ?? '—';
});

const ROW_BORDER_CYCLE: (string | undefined)[] = [undefined, 'bottom', 'top', 'both'];

/** Cycle the active row's border none → bottom → top → both → none. */
function cycleRowBorder(): void {
  const row = activeRow.value;
  if (row == null) return;
  const key = String(row);
  const cur = localRowBorders.value[key];
  const idx = ROW_BORDER_CYCLE.indexOf(cur ?? undefined);
  const next = ROW_BORDER_CYCLE[(idx + 1) % ROW_BORDER_CYCLE.length];
  if (next === undefined) {
    const { [key]: _drop, ...rest } = localRowBorders.value;
    localRowBorders.value = rest;
  } else {
    localRowBorders.value = { ...localRowBorders.value, [key]: next };
  }
  emitDoc();
}

/** CSS borders for a row: top/bottom edges on every cell of the row. */
function rowBorderStyle(row: number): Record<string, string> {
  const b = localRowBorders.value[String(row)];
  if (!b) return {};
  const line = '2px solid color-mix(in oklab, var(--color-base-content) 50%, transparent)';
  const out: Record<string, string> = {};
  if (b === 'top' || b === 'both') out.borderTop = line;
  if (b === 'bottom' || b === 'both') out.borderBottom = line;
  return out;
}

const BORDER_CYCLE: (string | undefined)[] = [undefined, 'right', 'left', 'both'];

/** Cycle the active column's border none → right → left → both → none. */
function cycleColumnBorder(): void {
  const col = activeColumn.value;
  if (!col) return;
  const cur = localColumns.value[col]?.border;
  const idx = BORDER_CYCLE.indexOf(cur ?? undefined);
  const next = BORDER_CYCLE[(idx + 1) % BORDER_CYCLE.length];
  patchColumn(col, { border: next });
}

function patchColumn(col: string, patch: Partial<SheetColumn>): void {
  const merged: SheetColumn = { ...localColumns.value[col], ...patch };
  if (merged.border === undefined && merged.width === undefined) {
    const { [col]: _drop, ...rest } = localColumns.value;
    localColumns.value = rest;
  } else {
    // strip explicit-undefined keys so the codec/emit stays sparse
    const clean: SheetColumn = {};
    if (merged.width !== undefined) clean.width = merged.width;
    if (merged.border !== undefined && merged.border !== '') clean.border = merged.border;
    localColumns.value = { ...localColumns.value, [col]: clean };
  }
  emitDoc();
}

const COLUMN_MIN_WIDTH = 48;
const COLUMN_DEFAULT_WIDTH = 112;

function columnWidth(col: string): number | null {
  return localColumns.value[col]?.width ?? null;
}

let resizeCol: string | null = null;
let resizeStartX = 0;
let resizeStartWidth = 0;

function startColumnResize(col: string, ev: PointerEvent): void {
  ev.preventDefault();
  ev.stopPropagation();
  resizeCol = col;
  resizeStartX = ev.clientX;
  resizeStartWidth = columnWidth(col) ?? COLUMN_DEFAULT_WIDTH;
  window.addEventListener('pointermove', onColumnResizeMove);
  window.addEventListener('pointerup', onColumnResizeEnd, { once: true });
}

function onColumnResizeMove(ev: PointerEvent): void {
  if (!resizeCol) return;
  const w = Math.max(COLUMN_MIN_WIDTH, Math.round(resizeStartWidth + (ev.clientX - resizeStartX)));
  // live update without persisting every pixel
  localColumns.value = {
    ...localColumns.value,
    [resizeCol]: { ...localColumns.value[resizeCol], width: w },
  };
}

function onColumnResizeEnd(): void {
  window.removeEventListener('pointermove', onColumnResizeMove);
  if (resizeCol) {
    // persist the final width via the sparse-normalising patch
    patchColumn(resizeCol, { width: localColumns.value[resizeCol]?.width });
  }
  resizeCol = null;
}

// ── Row height (drag on the row-number edge) ───────────────────────

const ROW_MIN_HEIGHT = 22;
const ROW_DEFAULT_HEIGHT = 30;

function rowHeight(row: number): number | null {
  return localRowHeights.value[String(row)] ?? null;
}

function rowStyle(row: number): Record<string, string> {
  const h = rowHeight(row);
  return h != null ? { height: `${h}px` } : {};
}

let resizeRow: number | null = null;
let rowResizeStartY = 0;
let rowResizeStartHeight = 0;

function startRowResize(row: number, ev: PointerEvent): void {
  ev.preventDefault();
  ev.stopPropagation();
  resizeRow = row;
  rowResizeStartY = ev.clientY;
  rowResizeStartHeight = rowHeight(row) ?? ROW_DEFAULT_HEIGHT;
  window.addEventListener('pointermove', onRowResizeMove);
  window.addEventListener('pointerup', onRowResizeEnd, { once: true });
}

function onRowResizeMove(ev: PointerEvent): void {
  if (resizeRow == null) return;
  const h = Math.max(ROW_MIN_HEIGHT, Math.round(rowResizeStartHeight + (ev.clientY - rowResizeStartY)));
  localRowHeights.value = { ...localRowHeights.value, [String(resizeRow)]: h };
}

function onRowResizeEnd(): void {
  window.removeEventListener('pointermove', onRowResizeMove);
  resizeRow = null;
  emitDoc(); // persist the final height
}

// ── Format actions (side panel) ────────────────────────────────────

/** The value of a string cell attribute shared by ALL selected cells,
 *  or undefined when they differ / none is set (→ panel shows "none"). */
function selectionCommon(attr: 'color' | 'background' | 'align' | 'numberFormat'): string | undefined {
  const addrs = selectedAddresses.value;
  if (!addrs.length) return undefined;
  const first = getCell(addrs[0])?.[attr];
  return addrs.every((a) => getCell(a)?.[attr] === first) ? (first ?? undefined) : undefined;
}

const selectionColor = computed(() => selectionCommon('color'));
const selectionBackground = computed(() => selectionCommon('background'));
const selectionAlign = computed(() => selectionCommon('align'));
const selectionNumberFormat = computed(() => selectionCommon('numberFormat') ?? '');
const selectionBold = computed(() =>
  selectedAddresses.value.length > 0 && selectedAddresses.value.every((a) => getCell(a)?.bold === true));
const selectionItalic = computed(() =>
  selectedAddresses.value.length > 0 && selectedAddresses.value.every((a) => getCell(a)?.italic === true));
const selectionHasFormat = computed(() =>
  selectedAddresses.value.some((a) => {
    const c = getCell(a);
    return c?.color || c?.background || c?.bold || c?.italic || c?.align
      || c?.numberFormat || c?.borders;
  }));

function toggleBold(): void { applyToSelection({ bold: selectionBold.value ? undefined : true }); }
function toggleItalic(): void { applyToSelection({ italic: selectionItalic.value ? undefined : true }); }
function setAlign(a: string): void {
  applyToSelection({ align: selectionAlign.value === a ? undefined : a });
}
function setNumberFormat(code: string): void {
  applyToSelection({ numberFormat: code ? code : undefined });
}

const NUMBER_FORMATS: { value: string; labelKey: string }[] = [
  { value: '', labelKey: 'documents.sheetView.fmtGeneral' },
  { value: '#,##0.00', labelKey: 'documents.sheetView.fmtNumber' },
  { value: '#,##0', labelKey: 'documents.sheetView.fmtInteger' },
  { value: '0%', labelKey: 'documents.sheetView.fmtPercent' },
  { value: '@', labelKey: 'documents.sheetView.fmtText' },
];

/** Apply a formatting patch to EVERY selected cell in one batch (one emit). */
function applyToSelection(patch: Partial<SheetCell>): void {
  const addrs = selectedAddresses.value;
  if (!addrs.length) return;
  const cells = [...localCells.value];
  const byField = new Map<string, number>();
  cells.forEach((c, i) => byField.set(c.field, i));
  for (const addr of addrs) {
    const idx = byField.get(addr);
    if (idx != null) {
      cells[idx] = { ...cells[idx], ...patch, field: addr };
    } else {
      cells.push({ field: addr, data: '', extra: {}, ...patch });
      byField.set(addr, cells.length - 1);
    }
  }
  localCells.value = cells.filter((c) => !cellShouldBeDropped(c));
  emitDoc();
}

/** Like applyToSelection but the patch is computed per cell (needed for
 *  borders, where each cell's new value depends on its current one). */
function applyPerCell(patchFn: (addr: string, cell: SheetCell | undefined) => Partial<SheetCell>): void {
  const addrs = selectedAddresses.value;
  if (!addrs.length) return;
  const cells = [...localCells.value];
  const byField = new Map<string, number>();
  cells.forEach((c, i) => byField.set(c.field, i));
  for (const addr of addrs) {
    const idx = byField.get(addr);
    const existing = idx != null ? cells[idx] : undefined;
    const patch = patchFn(addr, existing);
    if (idx != null) {
      cells[idx] = { ...cells[idx], ...patch, field: addr };
    } else {
      cells.push({ field: addr, data: '', extra: {}, ...patch });
      byField.set(addr, cells.length - 1);
    }
  }
  localCells.value = cells.filter((c) => !cellShouldBeDropped(c));
  emitDoc();
}

// ── Cell borders (per side, additive to column/row borders) ────────

function selectionBorderSide(side: string): boolean {
  const addrs = selectedAddresses.value;
  return addrs.length > 0 && addrs.every((a) => (getCell(a)?.borders ?? '').includes(side));
}

function toggleBorderSide(side: string): void {
  const all = selectionBorderSide(side);
  applyPerCell((_addr, cell) => {
    const cur = cell?.borders ?? '';
    const next = all ? cur.replace(side, '') : cur + side;
    return { borders: normalizeBorders(next) || undefined };
  });
}

/** Outer frame: enable the outward edges of the cells on the selection's
 *  perimeter, so a border is drawn around the whole selection. Additive. */
function applyOuterFrame(): void {
  const r = selectionRect.value;
  if (!r) return;
  applyPerCell((addr, cell) => {
    const p = cellPos(addr);
    if (!p) return {};
    let b = cell?.borders ?? '';
    if (p.row === r.minRow) b += 't';
    if (p.row === Math.min(r.maxRow, localRows.value)) b += 'b';
    if (p.pos === r.minPos) b += 'l';
    if (p.pos === r.maxPos) b += 'r';
    return { borders: normalizeBorders(b) || undefined };
  });
}

function clearBorders(): void {
  applyPerCell(() => ({ borders: undefined }));
}

const selectionHasBorders = computed(() =>
  selectedAddresses.value.some((a) => getCell(a)?.borders));

function setColor(color: string): void {
  applyToSelection({ color: color && color.length > 0 ? color : undefined });
}

function setBackground(bg: string): void {
  applyToSelection({ background: bg && bg.length > 0 ? bg : undefined });
}

function clearCellFormat(): void {
  applyToSelection({
    color: undefined, background: undefined,
    bold: undefined, italic: undefined, align: undefined, numberFormat: undefined,
    borders: undefined,
  });
}

// ── Helpers for template ───────────────────────────────────────────

const gridStyle = computed(() => {
  // Excel-like: fixed column widths (no 1fr) so the grid keeps its
  // natural width and scrolls horizontally instead of squeezing columns
  // into the viewport. Unlike `records`, a sheet is a spatial grid.
  const cols = localSchema.value
    .map((col) => `${columnWidth(col) ?? COLUMN_DEFAULT_WIDTH}px`)
    .join(' ');
  return { gridTemplateColumns: `2.5rem ${cols}` };
});

function columnBorderStyle(col: string): Record<string, string> {
  const b = localColumns.value[col]?.border;
  if (!b) return {};
  const line = '2px solid color-mix(in oklab, var(--color-base-content) 50%, transparent)';
  const out: Record<string, string> = {};
  if (b === 'left' || b === 'both') out.borderLeft = line;
  if (b === 'right' || b === 'both') out.borderRight = line;
  return out;
}

const rowNumbers = computed<number[]>(() => {
  const out: number[] = [];
  for (let r = 1; r <= localRows.value; r++) out.push(r);
  return out;
});

function isFormula(addr: string): boolean {
  const v = getValue(addr);
  return v.startsWith('=');
}

// ── Computed overlay (server-evaluated, finance-style) ──────────────

function computedMap(c?: SheetComputed): Map<string, SheetComputedValue> {
  const m = new Map<string, SheetComputedValue>();
  if (c) for (const v of c.values) m.set(v.field, v);
  return m;
}

const computedValues = ref<Map<string, SheetComputedValue>>(computedMap(props.doc.computed));
watch(() => props.doc.computed, (c) => { computedValues.value = computedMap(c); }, { deep: true });

const canRecalc = computed(() => !!(props.projectId && props.docPath));
const recalcing = ref(false);
let recalcTimer: ReturnType<typeof setTimeout> | null = null;

/** Recompute formulas server-side (Apache POI) and refresh the overlay. */
async function recalc(): Promise<void> {
  if (!canRecalc.value || recalcing.value) return;
  recalcing.value = true;
  try {
    const res = await brainFetch<SheetComputed>(
      'POST',
      `sheet/calc?projectId=${encodeURIComponent(props.projectId!)}`
        + `&path=${encodeURIComponent(props.docPath!)}`,
    );
    computedValues.value = computedMap(res);
  } catch {
    // best-effort; the "Neu berechnen" button retries
  } finally {
    recalcing.value = false;
  }
}

/** Debounced auto-recalc after an edit — long enough for the shell's
 *  content save to land first (the endpoint evaluates the persisted doc). */
function scheduleRecalc(): void {
  if (!canRecalc.value) return;
  if (recalcTimer) clearTimeout(recalcTimer);
  recalcTimer = setTimeout(() => void recalc(), 1500);
}

// ── XLSX / CSV import & export ──────────────────────────────────────

const importInput = ref<HTMLInputElement | null>(null);

async function exportFile(format: 'xlsx' | 'csv'): Promise<void> {
  if (!canRecalc.value) return;
  const q = `projectId=${encodeURIComponent(props.projectId!)}`
    + `&path=${encodeURIComponent(props.docPath!)}&format=${format}`;
  try {
    const { blob, filename } = await brainFetchBlob(`sheet/export?${q}`);
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = filename ?? `sheet.${format}`;
    document.body.appendChild(a);
    a.click();
    a.remove();
    URL.revokeObjectURL(url);
  } catch {
    // ignore
  }
}

function triggerImport(): void {
  importInput.value?.click();
}

async function onImportFile(e: Event): Promise<void> {
  const input = e.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = '';
  if (!file || !canRecalc.value) return;
  const format = file.name.toLowerCase().endsWith('.csv') ? 'csv' : 'xlsx';
  const form = new FormData();
  form.append('file', file);
  const q = `projectId=${encodeURIComponent(props.projectId!)}`
    + `&path=${encodeURIComponent(props.docPath!)}&format=${format}`;
  try {
    const res = await brainFetch<{ body: string; mimeType: string }>(
      'POST', `sheet/import?${q}`, { body: form },
    );
    if (res?.body) applyImportedBody(res.body, res.mimeType);
  } catch {
    // ignore
  }
}

/** Replace the local model with a freshly imported/serialised sheet body. */
function applyImportedBody(body: string, mimeType: string): void {
  const model = parseSheet(body, mimeType || 'application/json');
  localCells.value = cloneCells(model.cells);
  localSchema.value = deriveSchema(model.schema, model.cells);
  localRows.value = deriveRows(model.rows, model.cells);
  localColumns.value = cloneColumns(model.columns);
  localRowHeights.value = { ...model.rowHeights };
  localRowBorders.value = { ...model.rowBorders };
  computedValues.value = computedMap(model.computed);
  emitDoc();
  scheduleRecalc();
}

onMounted(() => {
  window.addEventListener('pointerup', endSelecting);
});
onBeforeUnmount(() => {
  if (recalcTimer) clearTimeout(recalcTimer);
  window.removeEventListener('pointermove', onColumnResizeMove);
  window.removeEventListener('pointermove', onRowResizeMove);
  window.removeEventListener('pointerup', endSelecting);
});

/** Displayed cell content: computed value for a formula cell (once
 *  evaluated), otherwise the raw source. Editing always shows the source. */
function cellDisplay(addr: string): string {
  const c = getCell(addr);
  if (!c) return '';
  let raw: string;
  if (c.data.startsWith('=')) {
    const cv = computedValues.value.get(addr);
    raw = cv ? cv.value : c.data;
  } else {
    raw = c.data;
  }
  return c.numberFormat ? applyNumberFormat(raw, c.numberFormat) : raw;
}

function cellIsError(addr: string): boolean {
  return computedValues.value.get(addr)?.type === 'error';
}

/** Excel-style: a left/general-aligned non-empty cell whose right neighbour
 *  is empty lets its text overflow into that empty space instead of being
 *  clipped with an ellipsis. */
function overflowsRight(addr: string): boolean {
  const c = getCell(addr);
  if (!c || c.align === 'right' || c.align === 'center') return false;
  if (!cellDisplay(addr)) return false;
  const p = cellPos(addr);
  if (!p) return false;
  const rightCol = localSchema.value[p.pos + 1];
  if (!rightCol) return true; // last visible column
  return getValue(rightCol + p.row) === '';
}

function cellStyle(addr: string): Record<string, string> {
  const c = getCell(addr);
  const m = /^([A-Z]+)([0-9]+)$/.exec(addr);
  // column + row borders form the base (additive); cell borders override per side.
  const out: Record<string, string> = m
    ? { ...columnBorderStyle(m[1]), ...rowBorderStyle(parseInt(m[2], 10)) }
    : {};
  if (c?.color) out.color = c.color;
  if (c?.background) out.background = c.background;
  if (c?.bold) out.fontWeight = '700';
  if (c?.italic) out.fontStyle = 'italic';
  if (c?.align) out.textAlign = c.align;
  const b = c?.borders;
  if (b) {
    const line = '2px solid color-mix(in oklab, var(--color-base-content) 75%, transparent)';
    if (b.includes('t')) out.borderTop = line;
    if (b.includes('r')) out.borderRight = line;
    if (b.includes('b')) out.borderBottom = line;
    if (b.includes('l')) out.borderLeft = line;
  }
  return out;
}

/** Apply an Excel-style number format code to a display value. Supports
 *  the common subset (text `@`, percent, grouping, fixed decimals). */
function applyNumberFormat(raw: string, code: string): string {
  if (code === '@') return raw;
  if (raw === '') return raw;
  const n = Number(raw);
  if (!Number.isFinite(n)) return raw;
  const isPct = code.includes('%');
  const useGrouping = code.includes(',');
  const dot = code.indexOf('.');
  const decimals = dot >= 0 ? code.slice(dot + 1).replace(/[^0#]/g, '').length : 0;
  const value = isPct ? n * 100 : n;
  const fmt = new Intl.NumberFormat(undefined, {
    useGrouping,
    minimumFractionDigits: decimals,
    maximumFractionDigits: decimals,
  });
  return fmt.format(value) + (isPct ? '%' : '');
}
</script>

<template>
  <div class="sheet-view">
    <div class="toolbar">
      <VIconButton
        icon="row-insert-above"
        :label="t('documents.sheetView.insertRowAbove')"
        @click="insertRowAbove"
      />
      <VIconButton
        icon="row-insert-below"
        :label="t('documents.sheetView.insertRow')"
        @click="insertRowBelow"
      />
      <VIconButton
        icon="column-insert-left"
        :label="t('documents.sheetView.insertColumnLeft')"
        @click="insertColumnLeft"
      />
      <VIconButton
        icon="column-insert-right"
        :label="t('documents.sheetView.insertColumn')"
        @click="insertColumnRight"
      />
      <VButton
        size="sm"
        variant="danger"
        :disabled="activeRow == null"
        @click="deleteSelectedRow"
      >{{ t('documents.sheetView.deleteRow') }}</VButton>
      <VButton
        size="sm"
        variant="danger"
        :disabled="!activeColumn || localSchema.length <= 1"
        @click="deleteSelectedColumn"
      >{{ t('documents.sheetView.deleteColumn') }}</VButton>
      <VButton
        v-if="activeColumn"
        size="sm"
        variant="plain"
        :title="t('documents.sheetView.columnBorderHint')"
        @click="cycleColumnBorder"
      >{{ t('documents.sheetView.columnBorder') }}: {{ columnBorderLabel }}</VButton>
      <VButton
        v-if="activeRow != null"
        size="sm"
        variant="plain"
        :title="t('documents.sheetView.rowBorderHint')"
        @click="cycleRowBorder"
      >{{ t('documents.sheetView.rowBorder') }}: {{ rowBorderLabel }}</VButton>
      <VIconButton
        v-if="canRecalc"
        :icon="recalcing ? 'loading' : 'refresh'"
        :disabled="recalcing"
        :label="t('documents.sheetView.recalc')"
        @click="recalc"
      />
      <VIconButton
        v-if="canRecalc"
        icon="upload"
        :label="t('documents.sheetView.importFile')"
        @click="triggerImport"
      />
      <VButton
        v-if="canRecalc"
        size="sm"
        variant="plain"
        icon="download"
        :title="t('documents.sheetView.exportXlsx')"
        @click="exportFile('xlsx')"
      >xlsx</VButton>
      <VButton
        v-if="canRecalc"
        size="sm"
        variant="plain"
        icon="download"
        :title="t('documents.sheetView.exportCsv')"
        @click="exportFile('csv')"
      >csv</VButton>
      <input
        ref="importInput"
        type="file"
        accept=".xlsx,.csv"
        class="hidden-file"
        @change="onImportFile"
      />
      <span class="hint">{{ t('documents.sheetView.hint') }}</span>
    </div>

    <div class="grid-and-panel">
      <div class="grid-wrap">
        <div class="header-row" :style="gridStyle">
          <span class="header-corner" aria-hidden="true" />
          <div
            v-for="col in localSchema"
            :key="col"
            class="header-col"
            :class="{ 'header-col--selected': activeColumn === col }"
            :style="columnBorderStyle(col)"
            :title="col"
            @click="selectColumn(col)"
          >
            <span class="header-col-label">{{ col }}</span>
            <span
              class="col-resize"
              @click.stop
              @pointerdown="startColumnResize(col, $event)"
            />
          </div>
        </div>
        <div
          v-for="row in rowNumbers"
          :key="row"
          class="data-row"
          :style="{ ...gridStyle, ...rowStyle(row) }"
        >
          <span
            class="row-num"
            :class="{ 'row-num--selected': activeRow === row }"
            @click="selectRow(row)"
          >
            {{ row }}
            <span
              class="row-resize"
              @click.stop
              @pointerdown="startRowResize(row, $event)"
            />
          </span>
          <template v-for="col in localSchema" :key="col + row">
            <input
              v-if="editingAddr === col + row"
              :ref="(el) => registerInput(col + row, el as Element | null)"
              v-model="editBuffer"
              type="text"
              class="cell-input"
              :style="cellStyle(col + row)"
              @blur="commitEdit"
              @keydown="onEditKeydown($event, col + row)"
            />
            <button
              v-else
              :ref="(el) => registerCellButton(col + row, el as Element | null)"
              type="button"
              tabindex="0"
              class="cell"
              :class="{
                'cell--selected': isSelected(col + row),
                'cell--active': selectedAddr === col + row,
                'cell--col-selected': activeColumn === col,
                'cell--row-selected': activeRow === row,
                'cell--formula': isFormula(col + row),
                'cell--error': cellIsError(col + row),
              }"
              :style="cellStyle(col + row)"
              :title="isFormula(col + row) ? getValue(col + row) : (col + row)"
              @pointerdown="onCellPointerDown(col + row, $event)"
              @pointerenter="onCellPointerEnter(col + row)"
              @dblclick="startEdit(col + row)"
              @keydown="onCellKeydown($event, col + row)"
            >
              <span
                class="cell-text"
                :class="{ 'cell-text--overflow': overflowsRight(col + row) }"
              >{{ cellDisplay(col + row) }}</span>
            </button>
          </template>
        </div>
      </div>

      <aside v-if="selectionCount > 0" class="panel">
        <h4>{{ t('documents.sheetView.cellProps') }}</h4>
        <p class="cell-addr">
          {{ selectionCount === 1
            ? selectedAddr
            : t('documents.sheetView.cellsSelected', { n: selectionCount }) }}
        </p>
        <label>
          {{ t('documents.sheetView.colorField') }}
          <div class="color-row">
            <input
              type="color"
              :value="selectionColor ?? '#1f2937'"
              @input="(e) => setColor((e.target as HTMLInputElement).value)"
            />
            <button
              type="button"
              class="clear-btn"
              :disabled="!selectionColor"
              @click="setColor('')"
            >{{ t('documents.sheetView.clear') }}</button>
          </div>
        </label>
        <label>
          {{ t('documents.sheetView.backgroundField') }}
          <div class="color-row">
            <input
              type="color"
              :value="selectionBackground ?? '#ffffff'"
              @input="(e) => setBackground((e.target as HTMLInputElement).value)"
            />
            <button
              type="button"
              class="clear-btn"
              :disabled="!selectionBackground"
              @click="setBackground('')"
            >{{ t('documents.sheetView.clear') }}</button>
          </div>
        </label>
        <label>
          {{ t('documents.sheetView.style') }}
          <div class="fmt-row">
            <VIconButton
              icon="bold"
              size="sm"
              :active="selectionBold"
              :label="t('documents.sheetView.bold')"
              @click="toggleBold"
            />
            <VIconButton
              icon="italic"
              size="sm"
              :active="selectionItalic"
              :label="t('documents.sheetView.italic')"
              @click="toggleItalic"
            />
            <span class="fmt-sep" aria-hidden="true" />
            <VIconButton
              icon="align-left"
              size="sm"
              :active="selectionAlign === 'left'"
              :label="t('documents.sheetView.alignLeft')"
              @click="setAlign('left')"
            />
            <VIconButton
              icon="align-center"
              size="sm"
              :active="selectionAlign === 'center'"
              :label="t('documents.sheetView.alignCenter')"
              @click="setAlign('center')"
            />
            <VIconButton
              icon="align-right"
              size="sm"
              :active="selectionAlign === 'right'"
              :label="t('documents.sheetView.alignRight')"
              @click="setAlign('right')"
            />
          </div>
        </label>
        <label>
          {{ t('documents.sheetView.numberFormat') }}
          <select
            class="fmt-select"
            :value="selectionNumberFormat"
            @change="(e) => setNumberFormat((e.target as HTMLSelectElement).value)"
          >
            <option v-for="f in NUMBER_FORMATS" :key="f.value" :value="f.value">
              {{ t(f.labelKey) }}
            </option>
          </select>
        </label>
        <label>
          {{ t('documents.sheetView.borders') }}
          <div class="fmt-row">
            <VIconButton
              icon="border-top"
              size="sm"
              :active="selectionBorderSide('t')"
              :label="t('documents.sheetView.borderTop')"
              @click="toggleBorderSide('t')"
            />
            <VIconButton
              icon="border-left"
              size="sm"
              :active="selectionBorderSide('l')"
              :label="t('documents.sheetView.borderLeft')"
              @click="toggleBorderSide('l')"
            />
            <VIconButton
              icon="border-right"
              size="sm"
              :active="selectionBorderSide('r')"
              :label="t('documents.sheetView.borderRight')"
              @click="toggleBorderSide('r')"
            />
            <VIconButton
              icon="border-bottom"
              size="sm"
              :active="selectionBorderSide('b')"
              :label="t('documents.sheetView.borderBottom')"
              @click="toggleBorderSide('b')"
            />
            <span class="fmt-sep" aria-hidden="true" />
            <VIconButton
              icon="border-outer"
              size="sm"
              :label="t('documents.sheetView.borderOuter')"
              @click="applyOuterFrame"
            />
            <VIconButton
              icon="border-clear"
              size="sm"
              :disabled="!selectionHasBorders"
              :label="t('documents.sheetView.borderClear')"
              @click="clearBorders"
            />
          </div>
        </label>
        <VButton
          size="sm"
          variant="plain"
          :disabled="!selectionHasFormat"
          @click="clearCellFormat"
        >{{ t('documents.sheetView.clearFormat') }}</VButton>
      </aside>

      <aside v-else class="panel panel--empty">
        <p class="panel-empty-hint">{{ t('documents.sheetView.emptySelectionHint') }}</p>
      </aside>
    </div>
  </div>
</template>

<style scoped>
.sheet-view {
  display: flex;
  flex-direction: column;
  gap: 0.5rem;
  font-size: 0.85rem;
  /* Fill the tab body so only the grid scrolls, not the whole page. */
  height: 100%;
  min-height: 0;
  min-width: 0;
}
.toolbar {
  display: flex;
  align-items: center;
  gap: 0.4rem;
  flex-wrap: wrap;
  flex: none;
}
.hint {
  font-size: 0.7rem;
  opacity: 0.55;
  margin-left: auto;
}
.hidden-file {
  display: none;
}
.grid-and-panel {
  display: flex;
  gap: 0.75rem;
  align-items: stretch;
  /* Take the remaining height and contain the grid's own scroll. */
  flex: 1 1 auto;
  min-height: 0;
  min-width: 0;
  overflow: hidden;
}
.grid-wrap {
  flex: 1 1 auto;
  min-width: 0;
  min-height: 0;
  border: 1px solid color-mix(in oklab, var(--color-base-content) 18%, transparent);
  border-radius: 0.4rem;
  background: var(--color-base-100);
  /* The single scroll container: sticky header + row numbers stay put. */
  overflow: auto;
}
.header-row,
.data-row {
  display: grid;
  align-items: stretch;
  border-bottom: 1px solid color-mix(in oklab, var(--color-base-content) 8%, transparent);
  /* Take the grid's natural (summed) width so it scrolls horizontally,
     but never shrink below the viewport (fills empty space on the right). */
  width: max-content;
  min-width: 100%;
}
.header-row {
  position: sticky;
  top: 0;
  z-index: 2;
  background: var(--color-base-200);
  border-bottom-color: color-mix(in oklab, var(--color-base-content) 18%, transparent);
}
.header-corner,
.row-num {
  background: var(--color-base-200);
  font-family: ui-monospace, monospace;
  font-size: 0.7rem;
  color: color-mix(in oklab, var(--color-base-content) 55%, transparent);
  display: flex;
  align-items: center;
  justify-content: center;
  border-right: 1px solid color-mix(in oklab, var(--color-base-content) 8%, transparent);
  min-height: 1.85rem;
}
.row-num {
  position: sticky;
  left: 0;
  z-index: 1;
  cursor: pointer;
  user-select: none;
}
.header-corner {
  position: sticky;
  left: 0;
  z-index: 3; /* above the sticky header row (2) and row numbers (1) */
}
.header-col {
  position: relative;
  font-family: ui-monospace, monospace;
  font-size: 0.75rem;
  text-align: center;
  padding: 0.35rem 0;
  letter-spacing: 0.04em;
  color: color-mix(in oklab, var(--color-base-content) 70%, transparent);
  border-right: 1px solid color-mix(in oklab, var(--color-base-content) 8%, transparent);
  cursor: pointer;
  user-select: none;
}
.header-col--selected {
  background: color-mix(in oklab, var(--color-primary) 28%, transparent);
  color: var(--color-base-content);
  font-weight: 700;
  box-shadow: inset 0 -3px 0 var(--color-primary);
}
.col-resize {
  position: absolute;
  top: 0;
  right: -3px;
  width: 7px;
  height: 100%;
  cursor: col-resize;
  z-index: 1;
}
.col-resize:hover {
  background: color-mix(in oklab, var(--color-primary) 50%, transparent);
}
.row-resize {
  position: absolute;
  left: 0;
  bottom: -3px;
  width: 100%;
  height: 7px;
  cursor: row-resize;
  z-index: 2;
}
.row-resize:hover {
  background: color-mix(in oklab, var(--color-primary) 50%, transparent);
}
/* Column / row highlight — a translucent overlay (::before) that alpha-blends
   over any cell background, so the highlight stays visible on coloured cells. */
.cell--col-selected::before,
.cell--row-selected::before {
  content: '';
  position: absolute;
  inset: 0;
  background: color-mix(in oklab, var(--color-primary) 10%, transparent);
  pointer-events: none;
  z-index: 0;
}
.row-num--selected {
  background: color-mix(in oklab, var(--color-primary) 28%, transparent);
  color: var(--color-base-content);
  font-weight: 700;
  box-shadow: inset -3px 0 0 var(--color-primary);
}
.cell,
.cell-input {
  position: relative;
  background: transparent;
  border: 1px solid transparent;
  padding: 0.25rem 0.4rem;
  text-align: left;
  font: inherit;
  color: inherit;
  outline: none;
  min-height: 1.85rem;
  cursor: cell;
  border-right: 1px solid color-mix(in oklab, var(--color-base-content) 8%, transparent);
  user-select: none;
}
.cell-input {
  cursor: text;
  user-select: text;
}
.cell:hover {
  background: color-mix(in oklab, var(--color-base-content) 4%, transparent);
}
/* Range selection — translucent overlay (::after) that alpha-blends over the
   cell's own background instead of replacing it (invisible otherwise). */
.cell--selected::after {
  content: '';
  position: absolute;
  inset: 0;
  background: color-mix(in oklab, var(--color-primary) 20%, transparent);
  pointer-events: none;
  z-index: 0;
}
.cell--active {
  /* the anchor cell of the selection */
  outline: 2px solid color-mix(in oklab, var(--color-primary) 70%, transparent);
  outline-offset: -1px;
  z-index: 1;
}
.cell--formula {
  box-shadow: inset 2px 0 0 var(--color-primary);
}
.cell--error {
  color: var(--color-error);
  box-shadow: inset 2px 0 0 var(--color-error);
}
.cell-text {
  display: block;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  /* above the selection/column/row overlays */
  position: relative;
  z-index: 1;
}
/* Excel-style spill into empty right neighbours. */
.cell-text--overflow {
  overflow: visible;
  text-overflow: clip;
  position: relative;
  z-index: 1;
}
.cell-input {
  border-color: var(--color-primary);
  box-shadow: 0 0 0 2px color-mix(in oklab, var(--color-primary) 20%, transparent);
  width: 100%;
}
.panel {
  width: 14rem;
  flex: 0 0 14rem;
  background: var(--color-base-100);
  border: 1px solid color-mix(in oklab, var(--color-base-content) 15%, transparent);
  border-radius: 0.5rem;
  padding: 0.7rem;
  display: flex;
  flex-direction: column;
  gap: 0.5rem;
  font-size: 0.82rem;
  align-self: flex-start;
}
.panel h4 {
  margin: 0;
  font-size: 0.7rem;
  text-transform: uppercase;
  letter-spacing: 0.04em;
  opacity: 0.65;
}
.cell-addr {
  font-family: ui-monospace, monospace;
  font-size: 0.95rem;
  margin: 0;
}
.panel label {
  display: flex;
  flex-direction: column;
  gap: 0.2rem;
  font-size: 0.72rem;
  opacity: 0.85;
}
.color-row {
  display: flex;
  gap: 0.4rem;
  align-items: center;
}
.color-row input[type="color"] {
  flex: 0 0 2.5rem;
  height: 1.85rem;
  border: 1px solid color-mix(in oklab, var(--color-base-content) 25%, transparent);
  border-radius: 0.25rem;
  background: transparent;
  cursor: pointer;
  padding: 0;
}
.clear-btn {
  background: transparent;
  border: 1px solid color-mix(in oklab, var(--color-base-content) 20%, transparent);
  border-radius: 0.25rem;
  padding: 0.2rem 0.5rem;
  font-size: 0.72rem;
  cursor: pointer;
  color: inherit;
}
.clear-btn:disabled {
  opacity: 0.4;
  cursor: not-allowed;
}
.fmt-row {
  display: flex;
  align-items: center;
  gap: 0.25rem;
  margin-top: 0.2rem;
}
.fmt-sep {
  width: 1px;
  height: 1.25rem;
  background: color-mix(in oklab, var(--color-base-content) 15%, transparent);
  margin: 0 0.15rem;
}
.fmt-select {
  width: 100%;
  margin-top: 0.2rem;
  padding: 0.25rem 0.35rem;
  border: 1px solid color-mix(in oklab, var(--color-base-content) 20%, transparent);
  border-radius: 0.3rem;
  background: var(--color-base-100);
  color: inherit;
  font: inherit;
}
.panel--empty {
  align-items: stretch;
  justify-content: center;
  min-height: 5rem;
}
.panel-empty-hint {
  font-size: 0.78rem;
  opacity: 0.55;
  text-align: center;
  font-style: italic;
  margin: 0;
}
</style>
