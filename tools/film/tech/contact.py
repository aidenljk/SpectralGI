"""Contact sheet of capture.cjs stills: contact.py OUT.jpg COLUMNS image..."""
import sys
from PIL import Image

out, columns, paths = sys.argv[1], int(sys.argv[2]), sys.argv[3:]
images = [Image.open(p).convert("RGB") for p in paths]
w, h = images[0].size
rows = (len(images) + columns - 1) // columns
sheet = Image.new("RGB", (columns * w, rows * h), (20, 20, 20))
for i, image in enumerate(images):
    sheet.paste(image, ((i % columns) * w, (i // columns) * h))
sheet.save(out, quality=90)
print(out, sheet.size)
