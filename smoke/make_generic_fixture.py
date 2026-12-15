"""Zips made the way other programs make them, for the emulator test: stored files with data
descriptors (phone apps writing to a stream), a name with an absolute path, an SSU file named
.xml, a table with no file ending, a zip in a zip, other documents; and a zip with one locked file."""
import io, os, subprocess, sys, tempfile, zipfile

out_dir, ssu_path = sys.argv[1], sys.argv[2]
ssu = open(ssu_path, "rb").read()
csv = b"Time,Temp (C),Volts (V)\r\n" + b"".join(b"09/16/2026 10:%02d:00,%d.5,28.%d\r\n" % (i, 40 + i, i % 10) for i in range(40))
txt = b"Date\tShock\tVibe\n" + b"".join(b"2026-09-16 10:%02d:00\t%d\t%d\n" % (i, i * 3, i) for i in range(40))

inner = io.BytesIO()
with zipfile.ZipFile(inner, "w", zipfile.ZIP_DEFLATED) as z:
    z.writestr("deeper/Temp0002.txt", txt)


class NoSeek(io.RawIOBase):
    def __init__(self):
        self.b = bytearray()

    def writable(self):
        return True

    def write(self, d):
        self.b += d
        return len(d)


ns = NoSeek()
with zipfile.ZipFile(ns, "w", zipfile.ZIP_STORED) as z:
    z.writestr("Job 12/Run 3/battery snapshot.xml", ssu)
    z.writestr("Job 12/Run 3/Batt0009", csv)
    z.writestr("Job 12/Run 3/stream.csv", csv)
    z.writestr("Job 12/notes.pdf", b"%PDF-1.4\n" + bytes(range(256)) * 8)
    z.writestr("Job 12/inner.zip", inner.getvalue())
    z.writestr("x/abs_table.csv", csv)
data = bytes(ns.b).replace(b"x/abs_table.csv", b"/abs_table.csvx"[:15])
data = data.replace(b"/abs_table.csvx", b"/xabs_table.csv")
open(os.path.join(out_dir, "Generic_Test.zip"), "wb").write(data)

with tempfile.TemporaryDirectory() as d:
    open(os.path.join(d, "open.csv"), "wb").write(csv)
    open(os.path.join(d, "locked.csv"), "wb").write(csv)
    target = os.path.join(out_dir, "Locked_Test.zip")
    if os.path.exists(target):
        os.remove(target)
    subprocess.run(["zip", "-q", "-j", target, os.path.join(d, "open.csv")], check=True)
    subprocess.run(["zip", "-q", "-j", "-P", "secret", target, os.path.join(d, "locked.csv")], check=True)
print("ok")
