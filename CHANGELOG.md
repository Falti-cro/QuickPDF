# QuickPDF changelog

## 0.6.0 — 2026-12-10
- Added persistent APK signing so updates can install over an existing QuickPDF installation without uninstalling (requires the four GitHub Actions repository secrets documented during setup).
- Reconciles the PDF index and folder navigation after file operations; Move, Copy, Rename and Delete run off the UI thread and report partial failures.
- Includes empty folders in Move to / Copy to destinations.
- Refreshes the library when QuickPDF returns to the foreground; avoids deleting index entries after incomplete scans.
- Separates folder and PDF sort directions, improves hidden-folder filtering, exposes PDF Details in selection mode, and adds double-tap zoom.
- Prunes obsolete thumbnail cache entries after a complete scan.

## 0.5.3 — 2026-12-10
- Implemented verified file operations for PDF move, copy, rename and delete, with collision checks and rollback on incomplete cross-folder moves.
- Added an explicit result dialog showing how many files succeeded and which failed; failed files remain selected for retry.
- Refreshes the indexed folder contents after file operations.

## 0.5.2 — 2026-12-10
- Restored APK delivery as a `QuickPDF-debug` artifact on the GitHub Actions run (14-day retention).
- Added view-aware Back navigation: close overlays and dialogs first, deselect PDFs in selection mode, return from a folder to the folder overview, and exit only from the main folder overview.

## 0.5.1 — 2026-12-10
- Added long-press on a PDF page in the viewer to reveal file details: name, size, last-modified date and full path.

## 0.5.0 — 2026-12-10
- Added an in-app PDF viewer; PDFs open inside QuickPDF instead of the default external viewer.
- Added vertical page scrolling, pinch-to-zoom, panning while zoomed, and left/right navigation between PDFs in the current folder.


## 0.4.0 — 2026-12-10
- Reworked the folder overview around the supplied QuickPic reference: two-column folder mosaic with a first-page PDF preview, folder name and PDF count.
- Added a three-column PDF grid with portrait first-page previews.
- Added long-press multi-selection and selection indicators.
- Added multi-file share, move, copy and delete actions, plus rename.
- Added folder and PDF sorting controls.
- Added a Show hidden toggle and a basic Settings screen.
- Preserved the local PDF index and thumbnail cache.

## 0.3.0
- Introduced the folder gallery and persistent PDF index/thumbnail caching.
