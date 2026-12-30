# matplotlib with text (fonts), pandas, pillow; a PDF for pdftotext. Prints OK lines.
import warnings
# A missing font or glyph fails the test.
warnings.filterwarnings("error", message=".*(findfont|Glyph .* missing).*")
import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import pandas as pd
from PIL import Image, ImageDraw, ImageFont

df = pd.DataFrame({"x": range(10), "y": [v * v for v in range(10)]})
assert df["y"].sum() == 285
print("OK pandas", pd.__version__)
fig, ax = plt.subplots(figsize=(4, 3), dpi=100)
ax.plot(df["x"], df["y"])
ax.set_title("Hello Carapace plot")
fig.savefig("/work/t/plot.png")
fig.savefig("/work/t/plot.pdf")
font = matplotlib.font_manager.findfont("DejaVu Sans", fallback_to_default=False)
print("OK matplotlib", matplotlib.__version__, font)
im = Image.open("/work/t/plot.png")
assert im.size == (400, 300), im.size
# Text drawn: the title row must have dark pixels.
title = im.convert("L").crop((100, 5, 300, 25))
assert min(title.getdata()) < 100, "no title text"
img = Image.new("RGB", (200, 50), "white")
ImageDraw.Draw(img).text((5, 5), "pillow", fill="black", font=ImageFont.truetype("DejaVuSans.ttf", 24))
assert min(img.convert("L").getdata()) < 100
print("OK pillow", Image.__version__)
