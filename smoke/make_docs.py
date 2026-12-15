"""Sample documents for the viewer tests (all made up)."""
import os, subprocess, sys, zipfile, io
from docx import Document
from docx.shared import Pt, RGBColor, Inches
from docx.enum.text import WD_BREAK
from PIL import Image, ImageDraw

out = sys.argv[1]
img = Image.new("RGB", (640, 360), (235, 241, 250))
d = ImageDraw.Draw(img)
d.rectangle([20, 20, 620, 340], outline=(30, 80, 160), width=6)
d.text((40, 40), "Pulser 705 - torque marks", fill=(20, 20, 20))
d.line([60, 300, 580, 120], fill=(200, 40, 40), width=8)
img.save(os.path.join(out, "photo.jpg"), quality=88)
png = io.BytesIO(); img.resize((320, 180)).save(png, "PNG"); png.seek(0)

doc = Document()
doc.add_heading("Tool Failure Report - Pulser 705", 0)
doc.add_heading("Summary", 1)
p = doc.add_paragraph("The tool lost pulses after ")
r = p.add_run("38 hours"); r.bold = True
p.add_run(" of circulating. The ")
r = p.add_run("lower end plenum"); r.italic = True
p.add_run(" was found packed with LCM. ")
r = p.add_run("Do not rerun without inspection."); r.font.color.rgb = RGBColor(0xC0, 0x10, 0x10); r.underline = True
doc.add_heading("Findings", 2)
for t in ["Poppet OD worn 0.012 in", "Orifice ID within spec", "Battery voltage steady at 28.6 V"]:
    doc.add_paragraph(t, style="List Bullet")
doc.add_heading("Actions", 2)
for t in ["Flush the plenum", "Replace the poppet", "Bench test before shipping"]:
    doc.add_paragraph(t, style="List Number")
table = doc.add_table(rows=1, cols=3)
table.style = "Table Grid"
hdr = table.rows[0].cells
hdr[0].text, hdr[1].text, hdr[2].text = "Part", "Serial", "Hours"
for row in [("Pulser", "705", "212.5"), ("DM", "1123", "188.0"), ("Battery", "BM-106", "96.2")]:
    cells = table.add_row().cells
    for c, v in zip(cells, row):
        c.text = v
doc.add_paragraph("Picture of the torque marks:")
doc.add_picture(png, width=Inches(3))
doc.add_paragraph().add_run().add_break(WD_BREAK.PAGE)
doc.add_heading("Notes", 1)
doc.add_paragraph("Tab\tseparated\tline and a second paragraph on page two.")
doc.save(os.path.join(out, "report.docx"))

for fmt in ["doc", "rtf", "pdf", "odt"]:
    subprocess.run(["soffice", "--headless", "--convert-to", fmt, "--outdir", out, os.path.join(out, "report.docx")],
                   check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

open(os.path.join(out, "tool.mwd"), "w", newline="\r\n").write(
    "Tool Serial: 2025\nFirmware: 3.5.3\nPulse Width: 0.8\nSSq1: Inc:12:P Azm:12:P Temp:8:p BatV:6:p\n"
    "TSq1: AtfA:6:P Gama:8:P\nMDec: 4.2\nGsf: 1.12\nBfs: 30\nHeader: 5\n")
open(os.path.join(out, "memory.raw"), "wb").write(bytes((i * 37) % 256 for i in range(4000)))
from openpyxl import Workbook
wb = Workbook(); ws = wb.active; ws.append(["a", "b"]); ws.append([1, 2]); wb.save(os.path.join(out, "sheet.xlsx"))
with zipfile.ZipFile(os.path.join(out, "Docs_Test.zip"), "w", zipfile.ZIP_DEFLATED) as z:
    for f in ["report.docx", "report.doc", "report.rtf", "report.pdf", "report.odt", "photo.jpg", "tool.mwd", "memory.raw", "sheet.xlsx"]:
        z.write(os.path.join(out, f), "Pre-Run 6/" + f)
print(sorted(os.listdir(out)))
