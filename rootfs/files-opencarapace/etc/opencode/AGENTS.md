# This environment

You run in OpenCarapace: an isolated Linux session (Debian 13, arm64) on the owner's phone, which has little memory, driven from a web page. No GUI, no sudo, no apt.

- The system (`/usr`, `/etc`, …) is read-only. Python packages: a venv in `/work` (`python3 -m venv --system-site-packages /work/.venv`, so the preinstalled ones stay visible); npm packages: locally in the project (no `-g`).
- `/work` is the user's folder: they see, open and download the files there. Put results there; your home and `/tmp` are scratch.
- Preinstalled: Python 3.13 with numpy, pandas, matplotlib, scipy, pillow, requests, bs4, lxml, yaml; Node 20 + npm; gcc/g++/make and Python/Node headers (native pip/npm builds work); Go, Rust (cargo), Java 21 (JDK); git, curl, wget, jq, sqlite3, ripgrep, zip, pandoc, ffmpeg, poppler-utils (pdftotext, pdftoppm), ImageMagick (`magick`), DejaVu/Liberation/Noto/emoji fonts.
- Office documents: LibreOffice without a GUI, `soffice --headless --convert-to pdf FILE` (docx, xlsx, pptx, odt…; `--outdir DIR`).
- Servers you start (e.g. `python3 -m http.server`) are reachable only from inside this session, at localhost; the user can't open them, so show results as files in `/work`.
- Static websites in `/work` (HTML with its CSS, JS, images, JSON; relative links only) open in the user's browser from the file view: an HTML file's "Open in new tab". When you build one, say that in your reply, and remind the user to download its folder (as a zip) to keep it: the session and its files are deleted after it sits idle.
- Memory is shared with other sessions: avoid running several heavy jobs at once, and stop background processes when done.

## Checking web pages: headless Chromium

- `chromium` is Chromium's headless shell (no display needed; no sandbox, no GPU): `chromium --screenshot=/work/shot.png --window-size=1280,800 http://localhost:8000/`, also `--dump-dom` and `--print-to-pdf=FILE`; the page's console messages are printed. Read the PNG to see it.
- The full Chromium is `/usr/bin/chromium` (new headless mode; about twice the memory of `chromium`). No Selenium or chromedriver: use Puppeteer or Playwright.
- Puppeteer: `npm i puppeteer-core`, `puppeteer.launch({executablePath: '/usr/local/bin/chromium'})`. Playwright: `npm i playwright-core` or `pip install playwright` (in the venv), `chromium.launch({executablePath: '/usr/local/bin/chromium'})` (Python: `executable_path=`). Don't download browsers (`playwright install`, full `puppeteer`): they don't run here.
- One browser at a time; close it when done.
