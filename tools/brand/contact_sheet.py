#!/usr/bin/env python3
"""A contact sheet of the app icon for each brand, and loose files for promotional material.

    python3 tools/brand/contact_sheet.py OUTDIR [--scale 2]

Writes, per brand (carapace, opencarapace), into OUTDIR/<brand>/:

  contact-sheet.svg / .png    the icon under the launcher masks, the themed icon, sizes, the mark
                              on light and dark, the wordmark, the colours
  icon-1024.png               the full-bleed square (stores and masks cut their own shape)
  icon-round-1024.png         the icon cut as a circle, transparent around it
  mark-512.png, mark-dark-512.png, mark-white-512.png   the crabs alone on transparent
  lockup-light.svg/.png, lockup-dark.svg/.png           the wordmark (PNG at 4x)

Drawn from the same masters as gen_icons.py (carapace-mark.svg, carapace-favicon-16.svg), at
whole device pixels per crab pixel so the edges stay crisp. Needs rsvg-convert.
"""
import argparse
import math
import os
import shutil
import subprocess

from gen_icons import HERE, pixels, path_d

FONT = 'system-ui, -apple-system, &quot;Segoe UI&quot;, Roboto, &quot;Noto Sans&quot;, Ubuntu, sans-serif'

BRANDS = {
    'carapace': dict(name='Carapace', accent='#c0432b', accent_dark='#ff8a6e',
                     bg='#faf8f6', bg_dark='#161412', text='#1f1b18', text_dark='#ece6e0',
                     soft='#fbe8e2', muted='#6f665f'),
    'opencarapace': dict(name='OpenCarapace', accent='#7a3fc2', accent_dark='#b993ff',
                         bg='#f8f7fb', bg_dark='#141319', text='#1b1a20', text_dark='#e8e6ee',
                         soft='#f1e9fb', muted='#67636f'),
}
# Android 13 themed icons take the wallpaper's colours; a typical pair of each.
THEMED_LIGHT = ('#d8e2ff', '#2b3a55')
THEMED_DARK = ('#2b3445', '#c3d0ec')

MARK = pixels(open(os.path.join(HERE, 'carapace-mark.svg')).read())
FAV = pixels(open(os.path.join(HERE, 'carapace-favicon-16.svg')).read())


def squircle(n, x, y, e=5, steps=96):
    """A superellipse |x|^e + |y|^e = 1 in an n-square at (x, y)."""
    r = n / 2
    pts = []
    for i in range(steps):
        t = 2 * math.pi * i / steps
        c, s = math.cos(t), math.sin(t)
        pts.append((x + r + r * math.copysign(abs(c) ** (2 / e), c),
                    y + r + r * math.copysign(abs(s) ** (2 / e), s)))
    return 'M' + 'L'.join(f'{a:.2f} {b:.2f}' for a, b in pts) + 'Z'


def shape(kind, n, x, y):
    if kind == 'circle':
        return f'<circle cx="{x + n / 2}" cy="{y + n / 2}" r="{n / 2}"/>'
    if kind == 'squircle':
        return f'<path d="{squircle(n, x, y)}"/>'
    if kind == 'rounded':
        return f'<rect x="{x}" y="{y}" width="{n}" height="{n}" rx="{n * 0.22:.2f}"/>'
    return f'<rect x="{x}" y="{y}" width="{n}" height="{n}"/>'


def icon(p, x, y, bg, fg, kind='square', uid=[0]):
    """The adaptive icon with p device pixels a crab pixel: the 108 dp canvas at 2.5 dp a crab
    pixel is 43.2 crab pixels wide, the mark's 24-pixel box centred, 0.5 crab pixel low."""
    n = round(43.2 * p)
    ox = round((n - 24 * p) / 2)
    oy = ox + round(p / 2)
    uid[0] += 1
    cid = f'c{uid[0]}'
    return n, (f'<clipPath id="{cid}">{shape(kind, n, x, y)}</clipPath>'
               f'<g clip-path="url(#{cid})"><rect x="{x}" y="{y}" width="{n}" height="{n}" fill="{bg}"/>'
               f'<path fill="{fg}" d="{path_d(MARK, p, x + ox, y + oy)}"/></g>')


def lockup(b, dark, k=1):
    """The wordmark: the mark and the name on a rounded tile (tools/brand/carapace-lockup-*.svg)."""
    w = 220 if b['name'] == 'Carapace' else 280
    bg, fg, tx = ((b['bg_dark'], b['accent_dark'], b['text_dark']) if dark
                  else (b['bg'], b['accent'], b['text']))
    return w * k, 56 * k, (
        f'<svg xmlns="http://www.w3.org/2000/svg" width="{w * k}" height="{56 * k}" viewBox="0 0 {w} 56">'
        f'<rect width="{w}" height="56" rx="10" fill="{bg}"/>'
        f'<path fill="{fg}" shape-rendering="crispEdges" d="{path_d(MARK, 2, 4, 4)}"/>'
        f'<text x="60" y="38.5" font-family="{FONT}" font-size="30" font-weight="650" '
        f'letter-spacing=".3" fill="{tx}">{b["name"]}</text></svg>')


def label(x, y, text, b, size=15, weight=500, anchor='start', fill=None):
    return (f'<text x="{x}" y="{y}" font-family="{FONT}" font-size="{size}" font-weight="{weight}" '
            f'text-anchor="{anchor}" fill="{fill or b["muted"]}">{text}</text>')


def sheet(b):
    W, M = 1600, 52
    out, y = [], 0

    # Title.
    lw, lh, lsvg = lockup(b, False, 2)
    out.append(f'<g transform="translate({M - 8},{M - 8})">{lsvg}</g>')
    out.append(label(W - M, M + 46, 'App icon · contact sheet', b, 22, 600, 'end', b['text']))
    out.append(label(W - M, M + 76, 'Three pixel crabs on a 24-pixel grid', b, 16, 400, 'end'))
    y = M + lh + 40

    def section(title):
        nonlocal y
        out.append(f'<line x1="{M}" x2="{W - M}" y1="{y}" y2="{y}" stroke="{b["text"]}" stroke-opacity=".12"/>')
        out.append(label(M, y + 34, title, b, 17, 650, fill=b['text']))
        y += 58

    # The launcher icon under the masks Android launchers use, and the themed icon.
    section('Launcher icon')
    x, n = M, 0
    for kind, cap in (('circle', 'Circle'), ('squircle', 'Squircle'), ('rounded', 'Rounded square'),
                      ('square', 'Full bleed')):
        n, g = icon(5, x, y, b['accent'], '#ffffff', kind)
        out += [g, label(x + n / 2, y + n + 28, cap, b, anchor='middle')]
        x += n + 40
    for (bg, fg), cap in ((THEMED_LIGHT, 'Themed, light'), (THEMED_DARK, 'Themed, dark')):
        n, g = icon(5, x, y, bg, fg, 'circle')
        out += [g, label(x + n / 2, y + n + 28, cap, b, anchor='middle')]
        x += n + 40
    y += n + 64

    # Sizes, at whole pixels per crab pixel; then the 16-grid drawing and the status-bar icon.
    section('Sizes')
    x, row = M, []
    for p in (4, 3, 2, 1):
        n, g = icon(p, x, 0, b['accent'], '#ffffff', 'squircle')
        row.append((x, n, g, f'{n} px'))
        x += n + 44
    top = y
    for x0, n, g, cap in row:
        dy = top + 173 - n
        out.append(f'<g transform="translate(0,{dy})">{g}</g>')
        out.append(label(x0 + n / 2, top + 173 + 28, cap, b, anchor='middle'))
    x += 16
    for k, cap in ((2, 'Favicon 32 px'), (1, 'Favicon 16 px')):
        s = 16 * k
        out.append(f'<path fill="{b["accent"]}" shape-rendering="crispEdges" d="{path_d(FAV, k, x + 30 - s / 2, top + 173 - s)}"/>')
        out.append(label(x + 30, top + 173 + 28, cap, b, anchor='middle'))
        x += 130
    out.append(f'<rect x="{x}" y="{top + 173 - 40}" width="140" height="40" rx="8" fill="#202124"/>')
    out.append(f'<path fill="#ffffff" shape-rendering="crispEdges" d="{path_d(MARK, 1, x + 12, top + 173 - 32)}"/>')
    out.append(label(x + 46, top + 173 - 15, '12:00', b, 14, 500, fill='#e8eaed'))
    out.append(label(x + 70, top + 173 + 28, 'Status bar 24 px', b, anchor='middle'))
    y = top + 173 + 64

    # The mark alone.
    section('Mark')
    x, t = M, 216
    for bg, fg, cap, line in ((b['bg'], b['accent'], 'On light', True),
                              (b['bg_dark'], b['accent_dark'], 'On dark', False),
                              (b['accent'], '#ffffff', 'On the accent', False),
                              ('#ffffff', '#000000', 'One colour', True),
                              ('#000000', '#ffffff', 'One colour, reversed', False),
                              (b['soft'], b['accent'], 'On the soft accent', False)):
        stroke = f' stroke="{b["text"]}" stroke-opacity=".12"' if line else ''
        out.append(f'<rect x="{x + .5}" y="{y + .5}" width="{t - 1}" height="{t - 1}" rx="16" fill="{bg}"{stroke}/>')
        out.append(f'<path fill="{fg}" shape-rendering="crispEdges" d="{path_d(MARK, 6, x + 36, y + 36)}"/>')
        out.append(label(x + t / 2, y + t + 28, cap, b, anchor='middle'))
        x += t + 40
    y += t + 64

    # The wordmark.
    section('Wordmark')
    x = M
    for dark, cap in ((False, 'Light'), (True, 'Dark')):
        lw, lh, s = lockup(b, dark, 2.4)
        out.append(f'<g transform="translate({x},{y})">{s}</g>')
        if not dark:
            out.append(f'<rect x="{x + .5}" y="{y + .5}" width="{lw - 1}" height="{lh - 1}" rx="24" fill="none" stroke="{b["text"]}" stroke-opacity=".12"/>')
        out.append(label(x, y + lh + 28, cap, b))
        x += lw + 40
    y += lh + 64

    # Colours.
    section('Colours')
    x = M
    for name, c in (('Accent', b['accent']), ('Accent, dark', b['accent_dark']), ('Soft accent', b['soft']),
                    ('Background', b['bg']), ('Background, dark', b['bg_dark']),
                    ('Text', b['text']), ('Text, dark', b['text_dark'])):
        out.append(f'<rect x="{x + .5}" y="{y + .5}" width="171" height="96" rx="12" fill="{c}" stroke="{b["text"]}" stroke-opacity=".12"/>')
        out.append(label(x, y + 124, name, b, 15, 600, fill=b['text']))
        out.append(label(x, y + 146, c, b, 14, 400))
        x += 172 + 28
    y += 146 + M

    return W, y, ''.join(out)


def write(path, text):
    with open(path, 'w') as f:
        f.write(text)


def png(svg_path, png_path, w, h):
    subprocess.run(['rsvg-convert', '-w', str(round(w)), '-h', str(round(h)), svg_path, '-o', png_path],
                   check=True)


def main():
    ap = argparse.ArgumentParser(description='Contact sheets and loose icon files for promotional material.')
    ap.add_argument('outdir')
    ap.add_argument('--scale', type=float, default=2, help="the sheet PNG's pixels per unit (default 2)")
    a = ap.parse_args()
    if not shutil.which('rsvg-convert'):
        raise SystemExit('contact_sheet.py: needs rsvg-convert (librsvg)')
    for key, b in BRANDS.items():
        d = os.path.join(a.outdir, key)
        os.makedirs(d, exist_ok=True)

        W, H, body = sheet(b)
        svg = (f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{H}" viewBox="0 0 {W} {H}">'
               f'<rect width="{W}" height="{H}" fill="#ffffff"/>{body}</svg>\n')
        write(os.path.join(d, 'contact-sheet.svg'), svg)
        png(os.path.join(d, 'contact-sheet.svg'), os.path.join(d, 'contact-sheet.png'), W * a.scale, H * a.scale)

        loose = {
            # 1024 = 43.2 × 23.7: drawn at 24 px a crab pixel on a 1037 canvas, cut to 1024 at whole pixels.
            'icon-1024': ('square', b['accent'], '#ffffff'),
            'icon-round-1024': ('circle', b['accent'], '#ffffff'),
        }
        for name, (kind, bg, fg) in loose.items():
            n, g = icon(24, 0, 0, bg, fg, kind)
            off = (n - 1024) // 2
            p = os.path.join(d, name + '.svg')
            write(p, f'<svg xmlns="http://www.w3.org/2000/svg" width="1024" height="1024" '
                     f'viewBox="{off} {off} 1024 1024">{g}</svg>\n')
            png(p, os.path.join(d, name + '.png'), 1024, 1024)
            os.remove(p)
        for name, fg in (('mark-512', b['accent']), ('mark-dark-512', b['accent_dark']), ('mark-white-512', '#ffffff')):
            p = os.path.join(d, name + '.svg')
            # 21 px a crab pixel: the 24-grid is 504 px, 4 px of margin round it.
            write(p, f'<svg xmlns="http://www.w3.org/2000/svg" width="512" height="512" viewBox="0 0 512 512">'
                     f'<path fill="{fg}" shape-rendering="crispEdges" d="{path_d(MARK, 21, 4, 4)}"/></svg>\n')
            png(p, os.path.join(d, name + '.png'), 512, 512)
            os.remove(p)
        for dark in (False, True):
            name = 'lockup-dark' if dark else 'lockup-light'
            w, h, s = lockup(b, dark)
            write(os.path.join(d, name + '.svg'), s + '\n')
            png(os.path.join(d, name + '.svg'), os.path.join(d, name + '.png'), w * 4, h * 4)
        print('wrote', d)


if __name__ == '__main__':
    main()
