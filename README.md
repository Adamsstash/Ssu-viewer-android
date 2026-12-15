# SSU Viewer for Android

Plots and exports Innova SMART-4 battery logs (`.ssu` snapshot files) on an Android phone, and plots `.txt` and `.csv` files such as tool memory exports. It does what SSU Viewer for Windows does:

- **Open files:** add `.ssu`, `.txt` and `.csv` files from the phone, Google Drive or email, or a whole folder; or share them to SSU Viewer from another app. Any zip works too (tool downloads sent on WhatsApp, folders zipped on a PC or Mac, zips from email or phone apps): every `.ssu`, `.txt` and `.csv` file inside is added, subfolders and zips inside zips included, along with battery files and tables whose names don't say so (an SSU snapshot saved as `.xml`, a table with no file ending). Binary files with nothing to show (like `.raw`) are skipped. Damaged or cut-off zips give up whatever came through whole, and password-protected files are named in the message. A single shared file opens straight away.
- **Documents:** PDFs, Word documents (`.docx`, old `.doc` and `.rtf`), pictures and any text file (a tool's `.mwd` setup, `.xml`, `.json`…) are kept too, from zips or shared on their own, and open in the app: PDF pages with pinch and double-tap zoom, Word documents with headings, lists, tables and pictures (old `.doc` files as text), pictures with zoom, text files as text. **Save as text…** or **Share as text** turns a Word document or a `.mwd` file into a `.txt`. Excel, PowerPoint and anything else open in another app from the ⋮ menu.
- **Text and CSV files:** every number column is plotted against the file's date/time column (or the row number when there isn't one). Title lines above the header, a units row, quoted CSV and dates like 01/01/2001 written by a tool whose clock wasn't set are handled. Files with nothing to plot, like event logs, show as text.
- **MicroPulse dumps:** the CSVs from a MicroPulse memory dump get their real column names and units (the `Key:, value` block above the header goes to File info). The telemetry log is split into one trace per variable (Toolface, Corrected Gamma, Inclination…), config and system logs show as text, and the lifetime environment log lists each histogram one bin per line with a bar.
- **Plot:** stacked, time-linked plots. Pinch to zoom, drag to pan, double-tap to fit, tap to read every channel at that moment, long-press and drag to scrub. Pick channels, jump to a session, switch times between local and UTC.
- **Plot files together:** check two or more files in the list (`.ssu`, `.txt` or `.csv`) and tap **Plot**. They're stacked on one time axis; pick the columns from each file, and shift a file's times by hours or minutes to line up clocks. Times in `.txt` and `.csv` files are read as the phone's local time.
- **Appearance:** Light, Dark, Newspaper (ink on cream paper, serif type) or match the phone (⋮ › Appearance… in the file list). PDF reports stay white.
- **Export CSV:** full CSV (every sample, a number in every cell), summary CSV (one row per charge-log record) and, optionally, Watson's exact layout. The files are byte-for-byte the same as the Windows program's.
- **Post-run evaluation:** select a run by tapping its start and end, drag the edges to adjust it, and get the pass/fail verdict, the checks, the run summary and a PDF report.
- **Thresholds:** set on the phone, with no password. The thresholds file has the same format as on Windows (`%APPDATA%\SSU Viewer\thresholds.json`), so it can be copied between the PC and the phone. A file brought over from the PC keeps the PC's admin password, so it still works when copied back.

## Install

1. Open the latest release on this repository's **Releases** page on the phone, and tap the `.apk` file.
2. If Android asks, allow your browser (or Files app) to install unknown apps.
3. Open **SSU Viewer**.

Updates install over the old version and keep the files and thresholds.

## How the APK is built

Every push to `main` runs `.github/workflows/build.yml` on GitHub's servers, which builds the release APK and publishes it as a release named `build-N`.

The APK is signed with `app/ssu-viewer.keystore`, so every build has the same signature and installs over the previous one. Keep this repository private.

To build it yourself instead: open the folder in Android Studio and choose **Build > Build App Bundle(s) / APK(s) > Build APK(s)**, or run `./gradlew assembleRelease`.

## Code

- `app/src/main/java/com/ssuviewer/core/`: the decoder, CSV writers, evaluation and thresholds file (plain Kotlin, ported line by line from `ssu_to_csv.py` and `run_eval.py`), and `Table.kt`, the `.txt`/`.csv` reader.
- `app/src/main/java/com/ssuviewer/app/`: the Android app (Jetpack Compose screens, the plot view, the PDF report).
