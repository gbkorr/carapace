# Playwright (Python) with the system Chromium.
import sys
from playwright.sync_api import sync_playwright
with sync_playwright() as p:
    b = p.chromium.launch(executable_path="/usr/local/bin/chromium")
    page = b.new_page()
    page.goto(sys.argv[1])
    print("OK playwright-python", b.version, page.text_content("#out"))
    page.screenshot(path="/work/t/pw-py.png")
    b.close()
