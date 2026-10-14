# P0 – PDF spike: results and decision

Date: 2026-10-14. Device: Lenovo Tab P11 Plus (TB-J616F, Helio G90T, Android 12).
Harness: `app/src/debug/.../PdfSpikeActivity.kt` (debug builds only); JVM tests: `PdfInkTest`.

## Decision

**PdfBox-Android 2.0.27.0 for reading/writing, Android `PdfRenderer` for page rendering.**
MuPDF and the "folder of SVG pages" fallback are not needed.

## What was tested

Input: a realistic 100-page PDF 1.6 with object streams and an xref stream (text, vector
figures, images), generated with Apache PDFBox 3 — the structure LaTeX/Word produce.

| Step (on the tablet) | Result |
|---|---|
| `PdfRenderer` open + page count | 36–67 ms |
| Render one page at 2000 px wide | 515–640 ms |
| PdfBox load + write 2 × 40 strokes + incremental save | 789 ms |
| Reload + replace a page's strokes + incremental save | 450 ms |
| Read back: strokes identical **including pressure** | yes |
| Create 100-page A4 notebook, 5 mm vector dot grid | 122 ms, 42 KB |
| Autosave in a writing session (reopen, write, incremental save, atomic replace) | ~270 ms each |
| 20 autosaves vs. compacted full save | 414 KB vs 383 KB (+8 %) |
| Peak heap | 135 MB of 256 MB |

Desktop check: PDFBox 3 (independent implementation) renders the ink with correct colours and
pressure-dependent width, and the notebook dot grid. Files for manual checks in other readers:
`spike-results/` (git-ignored).

## Storage format (as implemented in `pdf/PdfInk.kt`)

One standard `/Ink` annotation per stroke:
- `/AP /N`: Form XObject filling the Ink outline polygons → looks identical everywhere;
  selectable/deletable in Acrobat, Okular, Xodo…
- `/InkList`: centre line, for readers that regenerate appearances.
- `/InkNotesData`: Flate-compressed stream with the stroke JSON (points, pressure, brush);
  other readers ignore unknown keys.
- Page units: PDF points, origin top-left of the crop box, y down (like the canvas).

## Findings that shape M5/M6

1. **`PdfRenderer` draws no annotations** (neither display nor print mode). The app draws
   InkNotes strokes itself (needed for editing anyway). Other apps' annotations (e.g. Acrobat
   highlights) are invisible in InkNotes for now → M5: render them via their appearance streams.
2. **Never full-save imported PDFs**: PdfBox 2 cannot write object streams, a full save grew the
   paper from 125 KB to 308 KB. Imported PDFs: incremental saves only. Own notebooks may be
   compacted with a full save (e.g. on close when increments exceed ~25 %).
3. **Reuse unchanged annotation objects** (implemented): increments contain only new strokes;
   `write()` returns false when nothing changed, so no save happens.
4. **Size** ≈ 3.4 KB per (long, 61-point) test stroke. Real strokes are shorter; M6 should still
   round `/InkList` coordinates and simplify outline polygons.
5. **Rendering** ~0.5 s per page at full width: render visible pages at screen resolution in the
   background with an LRU bitmap cache, show a low-resolution version first while zooming.
6. **Saving while the file is open**: PdfBox reads lazily from the file, so saves go to a temp file
   in the same folder and replace the original atomically; the next save reopens the file.
7. Not yet handled: rotated pages and non-zero crop boxes (M5), encrypted PDFs (M5).

## Risks

- PdfBox-Android's last release is from January 2023 (port of PDFBox 2.0.27). It works well here;
  if it ever blocks us, the code touching it is confined to `pdf/`.
