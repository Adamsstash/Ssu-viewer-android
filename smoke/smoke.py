#!/usr/bin/env python3
"""Smoke test for SSU Viewer on an emulator.

Drives the debug build with adb and uiautomator, takes a screenshot after each
step and saves logs, the PDF report, the thresholds file and hashes of the
exported CSVs into the output folder.

    python3 smoke.py app-debug.apk fixtures-dir out-dir
"""
import hashlib
import json
import os
import re
import subprocess
import sys
import time
import traceback
import xml.etree.ElementTree as ET

APK, FIX, OUT = sys.argv[1], sys.argv[2], sys.argv[3]
PKG = "com.ssuviewer.app"
ACT = PKG + "/.MainActivity"
AUTH = PKG + ".files"
os.makedirs(OUT, exist_ok=True)
LOG = open(os.path.join(OUT, "steps.txt"), "w")
results = []
notes = {}
shot_no = 0
W, H = 1080, 2400
MODEL = ""


def log(*a):
    s = " ".join(str(x) for x in a)
    print(s, flush=True)
    LOG.write(s + "\n")
    LOG.flush()


def adb(*args, timeout=120, check=True, binary=False):
    r = subprocess.run(["adb", *args], capture_output=True, timeout=timeout)
    if check and r.returncode != 0:
        raise RuntimeError("adb %s failed: %s" % (" ".join(args)[:200], r.stderr.decode(errors="replace")[:400]))
    return r.stdout if binary else r.stdout.decode(errors="replace")


def sh(cmd, **kw):
    return adb("shell", cmd, **kw)


def shot(name):
    global shot_no
    shot_no += 1
    fn = "%02d_%s.png" % (shot_no, name)
    data = adb("exec-out", "screencap", "-p", binary=True)
    with open(os.path.join(OUT, fn), "wb") as f:
        f.write(data)
    log("  screenshot", fn)


def dump():
    last = ""
    for _ in range(6):
        r = subprocess.run(["adb", "exec-out", "uiautomator", "dump", "/dev/tty"], capture_output=True, timeout=60)
        out = r.stdout.decode(errors="replace")
        i0, i1 = out.find("<?xml"), out.rfind("</hierarchy>")
        if i0 >= 0 and i1 > 0:
            return ET.fromstring(out[i0:i1 + len("</hierarchy>")])
        last = out + r.stderr.decode(errors="replace")
        time.sleep(1)
    raise RuntimeError("uiautomator dump failed: " + last[:300])


def nodes():
    out = []
    for n in dump().iter("node"):
        m = re.match(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", n.get("bounds", ""))
        if not m:
            continue
        x0, y0, x1, y1 = map(int, m.groups())
        out.append(dict(text=n.get("text", ""), desc=n.get("content-desc", ""), cls=n.get("class", ""),
                        pkg=n.get("package", ""), enabled=n.get("enabled") == "true",
                        x0=x0, y0=y0, x1=x1, y1=y1))
    return out


def matches(n, label, exact):
    for v in (n["text"], n["desc"]):
        v = (v or "").strip().lower()
        if v and ((exact and v == label.lower()) or (not exact and label.lower() in v)):
            return True
    return False


def find(label, exact=True, ns=None):
    ns = nodes() if ns is None else ns
    for n in ns:
        if matches(n, label, exact) and n["x1"] > n["x0"] and n["y1"] > n["y0"]:
            return n
    return None


def texts(ns=None):
    ns = nodes() if ns is None else ns
    return [n["text"] or n["desc"] for n in ns if (n["text"] or n["desc"])]


def wait_until(pred, timeout=30, what="condition"):
    t0 = time.time()
    while time.time() - t0 < timeout:
        try:
            ns = nodes()
            r = pred(ns)
            if r:
                return r
        except Exception as e:
            log("  (dump error)", e)
        time.sleep(1)
    try:
        log("  on screen:", texts()[:60])
    except Exception:
        pass
    raise RuntimeError("timed out waiting for " + what)


def wait_for(label, timeout=30, exact=True):
    return wait_until(lambda ns: find(label, exact, ns), timeout, repr(label))


def center(n):
    return (n["x0"] + n["x1"]) // 2, (n["y0"] + n["y1"]) // 2


def tap_xy(x, y, pause=1.0):
    sh("input tap %d %d" % (x, y))
    time.sleep(pause)


def tap(label, timeout=20, exact=True, pause=1.2):
    n = wait_for(label, timeout, exact)
    x, y = center(n)
    log("  tap %r at %d,%d" % (label, x, y))
    tap_xy(x, y, pause)
    return n


def back(pause=1.2):
    sh("input keyevent 4")
    time.sleep(pause)


def type_text(s):
    sh("input text '%s'" % s)
    time.sleep(0.6)


def hide_keyboard():
    if "mInputShown=true" in sh("dumpsys input_method", check=False):
        back(1)


def swipe_up():
    sh("input swipe %d %d %d %d 500" % (W // 2, int(H * 0.8), W // 2, int(H * 0.35)))
    time.sleep(1.2)


def open_results():
    ns = nodes()
    if find("Post Run Evaluation", True, ns) or find("Select run again", True, ns) or find("Share PDF", True, ns):
        return
    tap("Details")
    wait_for("Post Run Evaluation", 15)
    time.sleep(1)


def results_tap(label, pause=1.5):
    open_results()
    for _ in range(4):
        n = find(label)
        if n:
            log("  tap %r at %d,%d" % ((label,) + center(n)))
            tap_xy(*center(n), pause=pause)
            return
        swipe_up()
    raise RuntimeError("couldn't find %r in the results" % label)


def alive():
    return sh("pidof " + PKG, check=False).strip() != ""


def view(uri_name, mime):
    out = sh("am start -W -a android.intent.action.VIEW -d content://%s/reports/%s -t %s -n %s" % (AUTH, uri_name, mime, ACT))
    log("  " + " | ".join(l.strip() for l in out.splitlines() if l.strip())[:300])


def snack(ns=None):
    """Text of the snackbar, if one is showing."""
    for t in texts(ns):
        if t.startswith(("Added", "Skipped", "Couldn't", "No .ssu", "No app", "Thresholds saved", "That password", "Saved", "Wrote",
                         "That file is", "Those ", "There are no")):
            return t
    return None


def table_ready(ns):
    busy = any((x["text"] or "").startswith("Reading ") for x in ns)
    hint = any((x["text"] or "").startswith(("Pinch to zoom",)) or "rows have dates far" in (x["text"] or "") for x in ns)
    text_mode = find("File info", True, ns) is not None and any("  " in (x["text"] or "") for x in ns)
    return not busy and (hint or text_mode)


def open_from_list(name, timeout=60):
    for _ in range(6):
        n = find(name)
        if n:
            tap_xy(*center(n), pause=1.5)
            return wait_until(table_ready, timeout, "%s to open" % name)
        sh("input swipe %d %d %d %d 400" % (W // 2, int(H * 0.75), W // 2, int(H * 0.35)))
        time.sleep(1)
    raise RuntimeError("%s isn't in the list" % name)


def plot_area(ns):
    """(x0, y0, x1, y1) of the plots: below the hint line, above the verdict bar."""
    hint = None
    for n in ns:
        t = n["text"]
        if t and (t.startswith(("Pinch to zoom", "Tap the START", "Now tap the END", "Drag the shaded")) or "rows have dates far" in t
                  or "·" in t and ":" in t or t.startswith("Row ")):
            if n["y0"] > 150:
                hint = n
                break
    top = hint["y1"] + 10 if hint else int(H * 0.2)
    bottom = H - 140
    d = find("Details", True, ns)
    if d:
        bottom = d["y0"] - 40
    return 0, top, W, bottom


def viewer_ready(ns):
    n = find("Select run", True, ns)
    busy = any((x["text"] or "").startswith("Reading ") for x in ns)
    return n is not None and n["enabled"] and not busy


def picker(ns):
    return any("documentsui" in n["pkg"] for n in ns)


def picker_go(path):
    """In the system file picker, go to the phone's storage and then down the given folders."""
    wait_until(picker, 25, "the file picker")
    time.sleep(2)
    ns = nodes()
    log("  picker shows:", texts(ns)[:40])
    dr = find("Show roots", True, ns)
    if dr:
        tap_xy(*center(dr), pause=1.5)
        ns = nodes()
        log("  roots:", texts(ns)[:40])
    root = None
    for label in [MODEL, "Internal storage", "gphone", "sdk_"]:
        if label:
            root = find(label, label != MODEL, ns) or find(label, False, ns)
            if root:
                break
    if root is None:
        raise RuntimeError("couldn't find the phone's storage in the picker")
    tap_xy(*center(root), pause=2)
    for p in path:
        tap(p, timeout=15, pause=2)


STEPS = []


def step(name):
    def deco(f):
        STEPS.append((name, f))
        return f
    return deco


# ---------------------------------------------------------------------------

@step("install and set up")
def s_setup():
    global W, H, MODEL
    adb("wait-for-device")
    m = re.search(r"(\d+)x(\d+)", sh("wm size"))
    if m:
        W, H = int(m.group(1)), int(m.group(2))
    MODEL = sh("getprop ro.product.model").strip()
    notes["device"] = dict(model=MODEL, release=sh("getprop ro.build.version.release").strip(),
                           sdk=sh("getprop ro.build.version.sdk").strip(),
                           heapsize=sh("getprop dalvik.vm.heapsize").strip(),
                           heapgrowthlimit=sh("getprop dalvik.vm.heapgrowthlimit").strip(), screen="%dx%d" % (W, H))
    log("  device", notes["device"])
    adb("install", "-r", APK, timeout=300)
    adb("logcat", "-c", check=False)
    sh("run-as %s mkdir -p cache/reports" % PKG)
    for f in ["test-a.ssu", "test-big.ssu", "test-tool.zip"]:
        adb("push", os.path.join(FIX, f), "/data/local/tmp/" + f)
        sh("cat /data/local/tmp/%s | run-as %s sh -c 'cat > cache/reports/%s'" % (f, PKG, f))
    log("  app cache:", sh("run-as %s ls -la cache/reports" % PKG).strip().replace("\n", " | "))
    adb("push", os.path.join(FIX, "test-a.ssu"), "/sdcard/Download/picked-from-phone.ssu")
    sh("mkdir -p /sdcard/Documents/SSUTest")
    q = {}
    for label, intent in [
        ("VIEW zip", "-a android.intent.action.VIEW -d content://x/y.zip -t application/zip"),
        ("VIEW x-zip-compressed", "-a android.intent.action.VIEW -d content://x/y.zip -t application/x-zip-compressed"),
        ("VIEW octet-stream", "-a android.intent.action.VIEW -d content://x/y.ssu -t application/octet-stream"),
        ("VIEW text/xml", "-a android.intent.action.VIEW -d content://x/y.ssu -t text/xml"),
        ("SEND zip", "-a android.intent.action.SEND -t application/zip"),
        ("SEND_MULTIPLE any", "-a android.intent.action.SEND_MULTIPLE -t application/octet-stream"),
    ]:
        out = sh("cmd package query-activities --brief " + intent, check=False)
        q[label] = PKG in out
    notes["intent_filters"] = q
    log("  intent filters:", q)
    if not all(q.values()):
        raise RuntimeError("the app doesn't show up for some intents: %s" % q)


@step("first launch")
def s_launch():
    sh("am start -W -n " + ACT)
    wait_for("Open battery snapshots", 30)
    shot("files_empty")


@step("add a file with the file picker")
def s_picker():
    tap("Add files")
    picker_go(["Download"])
    shot("picker_download")
    tap("picked-from-phone.ssu", 15, pause=2)
    ns = nodes()
    if picker(ns) and find("Select", True, ns):
        tap("Select", pause=2)
    wait_until(lambda ns: not picker(ns) and find("picked-from-phone.ssu", True, ns), 30, "the picked file in the list")
    ns = nodes()
    notes["picker_message"] = snack(ns)
    shot("files_after_picker")


@step("open a .ssu file from another app")
def s_view_ssu():
    view("test-a.ssu", "application/octet-stream")
    wait_for("test-a.ssu", 30)
    time.sleep(1.5)
    ns = nodes()
    notes["view_message"] = snack(ns)
    log("  message:", notes["view_message"])
    shot("files_after_view")


@step("open the file and show the plots")
def s_open():
    tap("test-a.ssu")
    wait_until(viewer_ready, 90, "the plots to load")
    time.sleep(2)
    shot("viewer")


@step("tap, long-press and pan the plots")
def s_gestures():
    ns = nodes()
    x0, y0, x1, y1 = plot_area(ns)
    y = y0 + 140
    tap_xy(W // 2, y, pause=1.5)
    ns = nodes()
    notes["cursor_text"] = next((t for t in texts(ns) if "·" in t and ":" in t), None)
    log("  cursor:", notes["cursor_text"])
    shot("cursor")
    sh("input swipe %d %d %d %d 900" % (int(W * 0.4), y, int(W * 0.4), y))
    time.sleep(1)
    sh("input swipe %d %d %d %d 400" % (int(W * 0.7), y + 200, int(W * 0.3), y + 200))
    time.sleep(1.5)
    shot("panned")
    tap("More")
    tap("Fit all")
    shot("fit_all")


@step("sessions list")
def s_sessions():
    tap("Show: Whole log")
    time.sleep(1)
    shot("sessions_menu")
    s1 = wait_for("Session 1", 10, exact=False)
    tap_xy(*center(s1), pause=2)
    shot("session_1")
    tap("More")
    tap("Fit all")


@step("channels dialog")
def s_channels():
    tap("More")
    tap("Channels…")
    shot("channels")
    tap("Done")


@step("file info")
def s_info():
    tap("File info")
    shot("file_info")
    tap("Close")


@step("select a run")
def s_run():
    tap("Select run")
    wait_for("Tap the START of the run on any plot.", 10)
    ns = nodes()
    x0, y0, x1, y1 = plot_area(ns)
    tap_xy(int(W * 0.30), y0 + 140, pause=1.5)
    wait_for("Now tap the END of the run.", 10)
    shot("pick_end")
    tap_xy(int(W * 0.80), y0 + 140, pause=2)
    wait_for("Post Run Evaluation", 20)
    time.sleep(1.5)
    shot("results")
    sh("input swipe %d %d %d %d 500" % (W // 2, int(H * 0.8), W // 2, int(H * 0.3)))
    time.sleep(1.5)
    shot("results_scrolled")


@step("share the PDF report")
def s_share_pdf():
    results_tap("Share PDF", pause=3)
    shot("share_sheet")
    back(1.5)
    files = sh("run-as %s ls cache/reports" % PKG).split()
    pdfs = [f for f in files if f.lower().endswith(".pdf")]
    log("  reports:", pdfs)
    if not pdfs:
        raise RuntimeError("no PDF was written")
    data = adb("exec-out", "run-as", PKG, "cat", "cache/reports/" + pdfs[0], binary=True)
    with open(os.path.join(OUT, "report_no_thresholds.pdf"), "wb") as f:
        f.write(data)
    notes["pdf"] = dict(name=pdfs[0], size=len(data), starts=data[:8].decode(errors="replace"))
    if not data.startswith(b"%PDF"):
        raise RuntimeError("the report isn't a PDF")


@step("set up thresholds (no password)")
def s_thresholds():
    results_tap("Thresholds…")
    wait_for("Post-run thresholds", 10)
    time.sleep(1)
    ns = nodes()
    notes["password_boxes_in_editor"] = len([n for n in ns if n["cls"] == "android.widget.EditText" and "password" in (n["text"] or "").lower()])
    shot("thresholds_editor")
    tap("Save", pause=1)
    wait_until(lambda ns: not find("Post-run thresholds", True, ns), 30, "the thresholds to save")
    time.sleep(1)
    ns = nodes()
    notes["thresholds_message"] = snack(ns)
    shot("after_thresholds_saved")
    data = adb("exec-out", "run-as", PKG, "cat", "files/thresholds.json", binary=True)
    with open(os.path.join(OUT, "thresholds.json"), "wb") as f:
        f.write(data)


@step("results with thresholds")
def s_results2():
    open_results()
    time.sleep(1)
    shot("results_with_thresholds")
    swipe_up()
    shot("results_with_thresholds_scrolled")
    results_tap("Share PDF", pause=3)
    back(1.5)
    files = sh("run-as %s ls -t cache/reports" % PKG).split()
    pdfs = [f for f in files if f.lower().endswith(".pdf")]
    data = adb("exec-out", "run-as", PKG, "cat", "cache/reports/" + pdfs[0], binary=True)
    with open(os.path.join(OUT, "report_with_thresholds.pdf"), "wb") as f:
        f.write(data)
    back(1.5)    # close the results
    if find("Post Run Evaluation"):
        back(1.5)


@step("drag the run's edge")
def s_drag_edge():
    ns = nodes()
    x0, y0, x1, y1 = plot_area(ns)
    y = y0 + 140
    shot("before_edge_drag")
    sh("input swipe %d %d %d %d 700" % (int(W * 0.80), y, int(W * 0.65), y))
    time.sleep(2)
    shot("after_edge_drag")
    if find("Post Run Evaluation"):
        notes["edge_drag_opened_results"] = True
        back()


@step("thresholds open again without a password")
def s_thr_again():
    tap("More")
    tap("Thresholds…")
    wait_for("Post-run thresholds", 10)
    notes["locked_dialog_seen"] = find("Thresholds are locked") is not None
    shot("thresholds_again")
    tap("Cancel")


@step("rotate the phone")
def s_rotate():
    sh("settings put system accelerometer_rotation 0")
    sh("settings put system user_rotation 1")
    time.sleep(3)
    shot("landscape")
    sh("settings put system user_rotation 0")
    time.sleep(3)
    wait_until(viewer_ready, 30, "the viewer after rotating")
    shot("portrait_again")


@step("export this file to a folder")
def s_export():
    tap("More")
    tap("Export this file…")
    wait_for("Export CSV files", 10)
    tap("UTC")
    shot("export_dialog")
    tap("Export", pause=2)
    picker_go(["Documents", "SSUTest"])
    shot("folder_picker")
    tap("Use this folder", pause=2)
    tap("Allow", pause=2)
    seen = []

    def done(ns):
        t = texts(ns)
        if any(x.startswith("Exporting") for x in t) and not seen:
            seen.append(1)
        return next((x for x in t if x.startswith("Wrote ") or x.startswith("Export cancelled")), None)

    msg = wait_until(done, 300, "the export to finish")
    notes["export_message"] = msg
    log("  export:", msg)
    shot("export_done")
    tap("Close")
    listing = sh("ls -l /sdcard/Documents/SSUTest")
    log("  folder:", listing.replace("\n", " | "))
    hashes = {}
    for name in sh("ls /sdcard/Documents/SSUTest").split():
        data = adb("exec-out", "cat", "/sdcard/Documents/SSUTest/" + name, binary=True, timeout=300)
        hashes[name] = dict(size=len(data), sha256=hashlib.sha256(data).hexdigest())
        with open(os.path.join(OUT, "head_" + name + ".txt"), "wb") as f:
            f.write(b"\n".join(data.split(b"\n")[:40]))
    notes["export_files"] = hashes


def on_list(ns):
    return find("SSU Viewer", True, ns) is not None and find("Back", True, ns) is None


@step("back to the list")
def s_back():
    tap("Back")
    wait_until(on_list, 10, "the file list")
    shot("files_list")


@step("open a zip of a tool download")
def s_zip():
    view("test-tool.zip", "application/zip")
    wait_for("battery-1.ssu", 30)
    time.sleep(1)
    ns = nodes()
    notes["zip_message"] = snack(ns)
    log("  message:", notes["zip_message"])
    shot("after_zip")
    names = [t for t in texts(ns) if t.lower().endswith(".ssu")]
    notes["list_after_zip"] = names


@step("share a file to the app")
def s_send():
    out = sh("am start -W -a android.intent.action.SEND -t application/octet-stream "
             "--eu android.intent.extra.STREAM content://%s/reports/test-big.ssu -n %s" % (AUTH, ACT))
    log("  " + " | ".join(l.strip() for l in out.splitlines() if l.strip())[:300])
    wait_for("test-big.ssu", 30)
    time.sleep(1)
    notes["send_message"] = snack()
    shot("after_send")


@step("open the biggest file")
def s_big():
    tap("test-big.ssu")
    wait_until(viewer_ready, 180, "the big file to load")
    time.sleep(2)
    shot("big_viewer")
    mem = sh("dumpsys meminfo " + PKG)
    with open(os.path.join(OUT, "meminfo_big.txt"), "w") as f:
        f.write(mem)
    m = re.search(r"TOTAL PSS:\s+(\d+)", mem) or re.search(r"TOTAL\s+(\d+)", mem)
    notes["big_total_pss_kb"] = int(m.group(1)) if m else None
    tap("Select run")
    ns = nodes()
    x0, y0, x1, y1 = plot_area(ns)
    tap_xy(int(W * 0.15), y0 + 140, pause=1.5)
    tap_xy(int(W * 0.9), y0 + 140, pause=2)
    wait_for("Post Run Evaluation", 60)
    time.sleep(1)
    shot("big_results")
    back()
    tap("Back")


@step("remove a file and check them all")
def s_list_ops():
    wait_until(on_list, 10, "the file list")
    tap("More")
    tap("Check all")
    shot("all_checked")
    tap("More")
    tap("Uncheck all")
    ns = nodes()
    rm = [n for n in ns if n["desc"] == "Remove"]
    if not rm:
        raise RuntimeError("no Remove buttons")
    tap_xy(*center(rm[0]), pause=1.5)
    shot("after_remove")


@step("restart the app")
def s_restart():
    sh("am force-stop " + PKG)
    time.sleep(1)
    sh("am start -W -n " + ACT)
    wait_for("battery-1.ssu", 30)
    time.sleep(2)
    notes["list_after_restart"] = [t for t in texts() if t.lower().endswith(".ssu")]
    shot("after_restart")


@step("start a clean list")
def s_clean():
    wait_until(on_list, 15, "the file list")
    tap("More")
    tap("Remove all")
    wait_for("Remove all files?", 5)
    shot("remove_all_confirm")
    n = [x for x in nodes() if (x["text"] or "") == "Remove all"]
    tap_xy(*center(n[-1]), pause=1.5)
    wait_for("Open battery snapshots", 10)


@step("open a tool download zip with .txt files")
def s_tool_zip():
    for f in ["Post_Run_Test.zip", "nothing.zip", "decoded.csv"]:
        adb("push", os.path.join(FIX, f), "/data/local/tmp/" + f)
        sh("cat /data/local/tmp/%s | run-as %s sh -c 'cat > cache/reports/%s'" % (f, PKG, f))
    view("Post_Run_Test.zip", "application/zip")
    wait_for("Batt0001.txt", 30)
    time.sleep(1)
    ns = nodes()
    notes["tool_zip_message"] = snack(ns)
    notes["tool_zip_list"] = [t for t in texts(ns) if t.lower().endswith((".txt", ".csv", ".ssu"))]
    log("  message:", notes["tool_zip_message"])
    shot("tool_zip_list")
    time.sleep(3)
    shot("tool_zip_list_rows")


@step("plot a tool .txt file")
def s_batt():
    open_from_list("Batt0001.txt")
    time.sleep(1.5)
    shot("batt_plot")
    ns = nodes()
    x0, y0, x1, y1 = plot_area(ns)
    tap_xy(W // 2, y0 + 140, pause=1.5)
    notes["batt_cursor"] = next((t for t in texts() if "/2026" in t and ":" in t), None)
    shot("batt_cursor")
    tap("More")
    shot("batt_menu")
    tap("Show all dates", pause=1.5)
    shot("batt_all_dates")
    tap("More")
    tap("Fit all")
    tap("More")
    tap("Plot against row numbers", pause=1)
    wait_until(table_ready, 30, "row numbers")
    time.sleep(1)
    shot("batt_rows")
    tap("More")
    tap("Plot against the dates", pause=1)
    wait_until(table_ready, 30, "dates again")


@step("table columns and info")
def s_table_dialogs():
    tap("More")
    tap("Columns…")
    shot("batt_columns")
    tap("Done")
    tap("File info")
    time.sleep(1)
    shot("batt_info")
    tap("Close")


@step("a table as text")
def s_table_text():
    tap("More")
    tap("Show as text", pause=2)
    wait_for("Record#", 15, exact=False)
    shot("batt_text")
    tap("More")
    tap("Show as plots", pause=1.5)
    wait_until(table_ready, 20, "the plots again")
    tap("Back")
    wait_until(on_list, 10, "the file list")


@step("time-at-temperature bars")
def s_temp():
    open_from_list("Temp0001.txt")
    time.sleep(1.5)
    ns = nodes()
    x0, y0, x1, y1 = plot_area(ns)
    tap_xy(int(W * 0.6), y0 + 200, pause=1.5)
    notes["temp_cursor"] = next((t for t in texts() if t.startswith("Row ")), None)
    shot("temp_bars")
    tap("Back")
    wait_until(on_list, 10, "the file list")


@step("events file shows as text")
def s_evnt():
    open_from_list("Evnt0001.txt")
    time.sleep(1.5)
    shot("evnt_text")
    tap("Back")
    wait_until(on_list, 10, "the file list")


@step("shock and vibration, gamma")
def s_shvb():
    open_from_list("ShVb0001.txt")
    time.sleep(1.5)
    shot("shvb_plot")
    tap("Back")
    wait_until(on_list, 10, "the file list")
    open_from_list("Gama0001.txt")
    time.sleep(1.5)
    shot("gama_plot")
    tap("Back")
    wait_until(on_list, 10, "the file list")


@step("one shared .csv opens straight away")
def s_csv():
    view("decoded.csv", "text/csv")
    wait_until(table_ready, 40, "decoded.csv to open")
    time.sleep(1.5)
    shot("csv_plot")
    tap("File info")
    time.sleep(1)
    shot("csv_info")
    tap("Close")
    tap("Back")
    wait_until(on_list, 10, "the file list")


@step("a zip with nothing to open")
def s_nothing():
    view("nothing.zip", "application/zip")
    n = wait_for("Nothing to open", 30)
    notes["nothing_dialog"] = [t for t in texts() if len(t) > 30]
    shot("nothing_dialog")
    tap("OK")


MP = "MicroPulse_0000_%s.csv"


def list_top():
    for _ in range(4):
        sh("input swipe %d %d %d %d 300" % (W // 2, int(H * 0.35), W // 2, int(H * 0.85)))
        time.sleep(0.4)
    time.sleep(0.8)


def columns_texts(tag):
    tap("More")
    tap("Columns…", pause=1.5)
    shot(tag + "_columns")
    t = texts()
    tap("Done")
    return t


def mp_open(part, tag, columns=True):
    to_list()
    list_top()
    open_from_list(MP % part)
    time.sleep(1.5)
    shot(tag)
    if columns:
        notes[tag + "_columns"] = columns_texts(tag)
    else:
        notes[tag + "_text"] = texts()[:90]


@step("MicroPulse dump: labels, telemetry, lifetime")
def s_micropulse():
    f = "MicroPulse_Test.zip"
    adb("push", os.path.join(FIX, f), "/data/local/tmp/" + f)
    sh("cat /data/local/tmp/%s | run-as %s sh -c 'cat > cache/reports/%s'" % (f, PKG, f))
    to_list()
    view(f, "application/zip")
    wait_for(MP % "CONTINUOUS_MEAS_20261011132347", 40)
    time.sleep(4)
    list_top()
    ns = nodes()
    notes["mp_message"] = snack(ns)
    notes["mp_list"] = [t for t in texts(ns) if "MicroPulse" in t or "to plot" in t or "text only" in t or ".raw" in t]
    shot("mp_list")
    mp_open("CONTINUOUS_MEAS_20261011132347", "mp_continuous")
    tap("File info")
    time.sleep(1)
    shot("mp_continuous_info")
    notes["mp_continuous_info"] = [t for t in texts() if len(t) > 3][:60]
    tap("Close")
    mp_open("TELEM_20261011132601", "mp_telem")
    mp_open("GAMMA_20261011132703", "mp_gamma")
    mp_open("VOLTAGES_20261011131411", "mp_voltages")
    mp_open("ENVIRONMENT_LIFETIME_20261011130758", "mp_environment", columns=False)
    sh("input swipe %d %d %d %d 400" % (W // 2, int(H * 0.8), W // 2, int(H * 0.25)))
    time.sleep(1)
    shot("mp_environment_more")
    mp_open("CONFIG_20261011132357", "mp_config", columns=False)
    mp_open("SYSTEM_20261011130803", "mp_system", columns=False)
    to_list()


def list_texts():
    """Every text in the file list, scrolling from the top to the bottom."""
    to_list()
    list_top()
    seen = []
    last = None
    for _ in range(12):
        ts = texts()
        for t in ts:
            if t not in seen:
                seen.append(t)
        if ts == last:
            break
        last = ts
        sh("input swipe %d %d %d %d 300" % (W // 2, int(H * 0.8), W // 2, int(H * 0.35)))
        time.sleep(0.8)
    return seen


@step("a zip from anywhere: odd zips, files found by what's in them")
def s_generic_zip():
    for f in ("Generic_Test.zip", "Locked_Test.zip"):
        adb("push", os.path.join(FIX, f), "/data/local/tmp/" + f)
        sh("cat /data/local/tmp/%s | run-as %s sh -c 'cat > cache/reports/%s'" % (f, PKG, f))
    to_list()
    # stored files with data descriptors, a name with an absolute path, an SSU named .xml, a table with no
    # ending, a zip in a zip; opened as the zip type Outlook and Windows use
    view("Generic_Test.zip", "application/x-zip-compressed")
    msg = wait_until(lambda ns: snack(ns) or find("Nothing to open", True, ns), 60, "a message after the zip")
    ns = nodes()
    notes["generic_message"] = snack(ns) or [t for t in texts(ns) if len(t) > 20]
    shot("generic_added")
    seen = list_texts()
    notes["generic_list"] = [t for t in seen if "Generic_Test.zip" in t or t in (
        "battery snapshot.xml", "Batt0009", "stream.csv", "Temp0002.txt", "xabs_table.csv", "notes.pdf")]
    missing = [n for n in ("battery snapshot.xml", "Batt0009", "stream.csv", "Temp0002.txt", "xabs_table.csv") if n not in seen]
    if missing:
        raise AssertionError("not added from the zip: %s (message: %s)" % (missing, notes["generic_message"]))
    if "notes.pdf" not in seen:
        raise AssertionError("notes.pdf wasn't added (documents are kept)")
    # the SSU file found by what's in it opens as a battery file
    to_list()
    list_top()
    for _ in range(8):
        n = find("battery snapshot.xml")
        if n:
            tap_xy(*center(n), pause=1.5)
            break
        sh("input swipe %d %d %d %d 400" % (W // 2, int(H * 0.75), W // 2, int(H * 0.35)))
        time.sleep(1)
    else:
        raise AssertionError("battery snapshot.xml isn't in the list")
    wait_until(viewer_ready, 90, "the battery viewer")
    shot("generic_ssu_viewer")
    to_list()
    # one file password-protected: the other is added, and the message says which one was locked
    view("Locked_Test.zip", "application/zip")
    wait_until(lambda ns: snack(ns) or find("Nothing to open", True, ns), 60, "a message after the locked zip")
    ns = nodes()
    notes["locked_message"] = snack(ns) or [t for t in texts(ns) if len(t) > 20]
    shot("locked_zip")
    if "password" not in str(notes["locked_message"]):
        raise AssertionError("the message doesn't mention the locked file: %s" % notes["locked_message"])
    to_list()


DOCS = ["report.pdf", "report.docx", "report.doc", "report.rtf", "photo.jpg", "tool.mwd", "sheet.xlsx", "report.odt"]


def open_doc(name, wait_text, tag, timeout=40):
    to_list()
    list_top()
    for _ in range(10):
        n = find(name)
        if n:
            tap_xy(*center(n), pause=2.0)
            break
        sh("input swipe %d %d %d %d 400" % (W // 2, int(H * 0.75), W // 2, int(H * 0.35)))
        time.sleep(1)
    else:
        raise AssertionError("%s isn't in the list" % name)
    if wait_text:
        wait_until(lambda ns: any(wait_text in (x["text"] or "") for x in ns), timeout, repr(wait_text))
    else:
        time.sleep(5)
    shot(tag)
    return texts()


@step("documents from a zip: PDF, Word, picture, .mwd as text")
def s_docs():
    f = "Docs_Test.zip"
    adb("push", os.path.join(FIX, f), "/data/local/tmp/" + f)
    sh("cat /data/local/tmp/%s | run-as %s sh -c 'cat > cache/reports/%s'" % (f, PKG, f))
    to_list()
    view(f, "application/zip")
    wait_until(lambda ns: snack(ns) or find("Nothing to open", True, ns), 60, "a message after the zip")
    notes["docs_message"] = snack(nodes())
    time.sleep(4)   # the list lines (pages, words) are read in the background
    shot("docs_added")
    seen = list_texts()
    notes["docs_list"] = [t for t in seen if any(t.startswith(d) for d in DOCS) or " · " in t and any(
        k in t for k in ("PDF", "Word", "Picture", "Text", "Rich", "Excel", "Document"))]
    missing = [d for d in DOCS if d not in seen]
    if missing:
        raise AssertionError("not added from the zip: %s (message: %s)" % (missing, notes["docs_message"]))
    if "memory.raw" in seen:
        raise AssertionError("memory.raw was added")
    list_top()
    shot("docs_list")
    open_doc("report.pdf", None, "doc_pdf")
    sh("input swipe %d %d %d %d 300" % (W // 2, int(H * 0.8), W // 2, int(H * 0.25)))
    time.sleep(3)
    shot("doc_pdf_scrolled")
    notes["docx_text"] = open_doc("report.docx", "Tool Failure Report - Pulser 705", "doc_docx")[:40]
    sh("input swipe %d %d %d %d 300" % (W // 2, int(H * 0.8), W // 2, int(H * 0.3)))
    time.sleep(2)
    shot("doc_docx_scrolled")
    notes["doc_text"] = open_doc("report.doc", "Battery voltage steady at 28.6 V", "doc_doc")[:30]
    notes["rtf_text"] = open_doc("report.rtf", "Flush the plenum", "doc_rtf")[:30]
    open_doc("photo.jpg", None, "doc_photo")
    notes["mwd_text"] = open_doc("tool.mwd", "Pulse Width: 0.8", "doc_mwd")[:20]
    tap("More")
    tap("Share as text", pause=2.5)
    shot("doc_share_text")
    notes["share_text_screen"] = texts()[:12]
    back(1.5)
    notes["xlsx"] = open_doc("sheet.xlsx", "Open in another app", "doc_xlsx")[:12]
    tap("Open in another app", pause=3)
    shot("doc_xlsx_open")
    notes["xlsx_open"] = snack(nodes()) or texts()[:10]
    to_list()


@step("a big CSV (600,000 rows)")
def s_big_csv():
    import random
    path = os.path.join(OUT, "..", "big.csv")
    with open(path, "w") as f:
        f.write("Date/Time,Elapsed (s),Battery Voltage (V),Current (mA),Max Current (mA),Temp (°C),Shock XY (g),Shock Z (g),"
                "Vibration XY (g),Vibration Z (g),Average Current (mA),Min Battery Voltage (V),Average Battery Voltage (V),Num Shocks Z\n")
        t0 = 1774567534
        rnd = random.Random(3)
        v = 28.0
        for i in range(600000):
            t = time.gmtime(t0 + i)
            v = min(29.0, max(25.0, v + rnd.choice((-0.003, 0, 0.003))))
            f.write("%02d/%02d/%04d %02d:%02d:%02d,%d,%.3f,%.3f,%.3f,%d,%d,%d,%.1f,%.1f,%.3f,%.3f,%.3f,%d\n" % (
                t.tm_mon, t.tm_mday, t.tm_year, t.tm_hour, t.tm_min, t.tm_sec, i, v, 200 + rnd.random() * 30, 230 + rnd.random() * 40,
                60 + i // 20000, rnd.randint(0, 9), rnd.randint(0, 5), rnd.random() * 3, rnd.random() * 2, 210.0, v - 0.2, v - 0.1, 0))
    log("  big.csv", os.path.getsize(path), "bytes")
    adb("push", path, "/data/local/tmp/big.csv", timeout=300)
    sh("cat /data/local/tmp/big.csv | run-as %s sh -c 'cat > cache/reports/big.csv'" % PKG, timeout=300)
    t0 = time.time()
    view("big.csv", "text/csv")
    wait_until(table_ready, 240, "big.csv to open")
    notes["big_csv_seconds"] = round(time.time() - t0, 1)
    time.sleep(2)
    shot("big_csv")
    mem = sh("dumpsys meminfo " + PKG)
    with open(os.path.join(OUT, "meminfo_big_csv.txt"), "w") as f:
        f.write(mem)
    m = re.search(r"TOTAL PSS:\s+(\d+)", mem) or re.search(r"TOTAL\s+(\d+)", mem)
    notes["big_csv_total_pss_kb"] = int(m.group(1)) if m else None
    tap("Back")
    wait_until(on_list, 10, "the file list")
    shot("final_list")


def check_file(name):
    """Tick the box on the file's row in the list."""
    ns = nodes()
    n = find(name, True, ns)
    if n is None:
        raise RuntimeError("%s isn't on screen" % name)
    cy = (n["y0"] + n["y1"]) // 2
    boxes = [b for b in ns if b["cls"] == "android.widget.CheckBox"]
    if boxes:
        b = min(boxes, key=lambda b: abs((b["y0"] + b["y1"]) // 2 - cy))
        tap_xy(*center(b), pause=0.8)
    else:
        tap_xy(int(W * 0.07), cy + 30, pause=0.8)


@step("plot three files together")
def s_together():
    wait_until(on_list, 10, "the file list")
    for name in ["Batt0001.txt", "Gama0001.txt", "BM-7.ssu"]:
        check_file(name)
    shot("three_checked")
    tap("Plot (3)", pause=2)
    wait_for("Plotted together", 15)
    wait_until(lambda ns: find("Pinch to zoom", False, ns) is not None, 120, "the plots")
    time.sleep(2)
    shot("together")
    ns = nodes()
    x0, y0, x1, y1 = plot_area(ns)
    tap_xy(W // 2, y0 + 140, pause=1.5)
    notes["together_cursor"] = next((t for t in texts() if "/2026" in t and ":" in t), None)
    shot("together_cursor")
    tap("More")
    tap("Columns…")
    time.sleep(1)
    shot("together_columns")
    tap("Done")
    tap("More")
    tap("Line up the clocks…")
    time.sleep(1)
    plus = [n for n in nodes() if (n["text"] or "") == "+1 h"]
    if not plus:
        raise RuntimeError("no +1 h button")
    tap_xy(*center(plus[0]), pause=2)
    notes["shift_text"] = next((t for t in texts() if t.startswith("+1 h")), None) or [t for t in texts() if " h " in t]
    shot("together_shift")
    tap("Done", pause=1.5)
    shot("together_shifted")
    tap("Back")
    wait_until(on_list, 10, "the file list")


def edit_boxes(ns=None):
    ns = nodes() if ns is None else ns
    return [n for n in ns if n["cls"] == "android.widget.EditText"]


def scroll_find(label, exact=True, tries=10, down=True):
    for _ in range(tries):
        n = find(label, exact)
        if n:
            return n
        if down:
            swipe_up()
        else:
            sh("input swipe %d %d %d %d 400" % (W // 2, int(H * 0.35), W // 2, int(H * 0.8)))
            time.sleep(1.2)
    raise RuntimeError("couldn't find %r" % label)


def to_list():
    """Back out of dialogs and viewers to the file list."""
    for _ in range(5):
        if on_list(nodes()):
            return
        back(1.2)
    wait_until(on_list, 10, "the file list")


def tap_found(n, pause=1.2):
    tap_xy(*center(n), pause=pause)


@step("custom plots: formula, overlay, X-Y, template")
def s_custom():
    to_list()
    tap("BM-7.ssu")
    wait_until(viewer_ready, 90, "BM-7 to load")
    tap("More")
    tap("Overlay & custom plots…", pause=2)
    wait_for("Custom plots", 10)
    shot("custom_editor")
    # a formula: Current ÷ 1000
    tap_found(scroll_find("+ Formula"))
    tap_found(scroll_find("Pick a trace…"))
    tap("Current (mA)")
    tap("÷", pause=0.8)
    tap_found(scroll_find("Number"), pause=1)
    swipe_up()           # the number box appears under the chip
    chip = find("Number")
    boxes = [b for b in edit_boxes() if b["y0"] > chip["y1"] - 5 and b["y1"] < H - 150]
    if not boxes:
        raise RuntimeError("no number box on screen")
    tap_found(boxes[0], pause=0.8)
    type_text("1000")
    hide_keyboard()
    notes["formula_name"] = next((t for t in texts() if "1000" in t and "Current" in t), None)
    shot("custom_formula")
    # overlay the formula and Max Current on the first plot
    scroll_find("Plots", down=False)
    tap_found(find("Add traces"))
    time.sleep(0.5)
    tap_found(scroll_find("Max Current (mA)"), pause=0.6)
    tap_found(scroll_find("Current ÷ 1000"), pause=0.6)
    shot("custom_picker")
    tap("Add")
    # an X–Y plot: Battery Voltage against Temp
    tap_found(scroll_find("+ X–Y plot"))
    tap_found(scroll_find("Pick a trace…"))
    tap("Temp (°C)")
    xa = scroll_find("X axis:")
    adds = [n for n in nodes() if (n["text"] or "") == "Add traces" and n["y0"] > xa["y1"]]
    if not adds:
        swipe_up()
        xa = find("X axis:")
        adds = [n for n in nodes() if (n["text"] or "") == "Add traces" and (xa is None or n["y0"] > xa["y1"])]
    tap_found(adds[0])
    tap_found(scroll_find("Battery Voltage (V)"), pause=0.6)
    tap("Add")
    shot("custom_xy_card")
    # save it as a template
    tap_found(scroll_find("Save as template…"))
    box = edit_boxes()[0]
    tap_found(box, pause=0.8)
    type_text("Battery%scheck")
    hide_keyboard()
    tap("Save", pause=1.5)
    notes["template_message"] = snack()
    tap("Apply", pause=2)
    wait_until(viewer_ready, 30, "the viewer")
    time.sleep(1.5)
    shot("custom_applied")
    ns = nodes()
    x0, y0, x1, y1 = plot_area(ns)
    tap_xy(W // 2, y0 + 150, pause=1.5)
    shot("custom_cursor")
    sh("input swipe %d %d %d %d 500" % (W // 2, int(H * 0.75), W // 2, int(H * 0.3)))
    time.sleep(1.2)
    shot("custom_scrolled")
    tap("Back")
    wait_until(on_list, 10, "the file list")


@step("templates from a .txt file")
def s_templates():
    to_list()
    open_from_list("Batt0001.txt")
    tap("More")
    tap("Overlay & custom plots…", pause=2)
    tap_found(scroll_find("Use a template…"))
    time.sleep(1)
    notes["templates_listed"] = [t for t in texts() if "check" in t.lower()]
    shot("templates_list")
    tap("Close")
    tap("Cancel")
    tap("Back")
    wait_until(on_list, 10, "the file list")


@step("appearance: dark and newspaper")
def s_looks():
    to_list()
    for label, tag in (("Dark", "dark"), ("Newspaper", "paper")):
        tap("More")
        tap("Appearance…", pause=1.5)
        tap(label, pause=1.5)
        shot("look_%s_dialog" % tag)
        tap("Done", pause=1)
        list_top()
        shot("look_%s_list" % tag)
        tap("BM-7.ssu")
        wait_until(viewer_ready, 90, "BM-7 to load")
        time.sleep(1.5)
        ns = nodes()
        x0, y0, x1, y1 = plot_area(ns)
        tap_xy(W // 2, y0 + 150, pause=1.5)
        shot("look_%s_viewer" % tag)
        tap("Back")
        wait_until(on_list, 10, "the file list")
        open_from_list("Batt0001.txt")
        time.sleep(1)
        shot("look_%s_table" % tag)
        tap("More")
        tap("Overlay & custom plots…", pause=2)
        shot("look_%s_editor" % tag)
        tap("Cancel")
        tap("Back")
        wait_until(on_list, 10, "the file list")
        open_doc("report.docx", "Tool Failure Report - Pulser 705", "look_%s_docx" % tag)
        to_list()
    tap("More")
    tap("Appearance…", pause=1.5)
    tap("Light")
    tap("Done")


QUICK = ["install and set up", "first launch", "open a tool download zip with .txt files",
         "one shared .csv opens straight away", "a zip with nothing to open", "MicroPulse dump: labels, telemetry, lifetime",
         "a zip from anywhere: odd zips, files found by what's in them", "documents from a zip: PDF, Word, picture, .mwd as text",
         "appearance: dark and newspaper"]


def main():
    for name, f in STEPS:
        if name not in QUICK:
            continue
        log("== " + name)
        t0 = time.time()
        ok, err = True, ""
        try:
            if name != "install and set up" and not alive() and name != "first launch":
                log("  app wasn't running; starting it")
                sh("am start -W -n " + ACT)
                time.sleep(3)
            f()
        except Exception as e:
            ok, err = False, "%s: %s" % (type(e).__name__, e)
            log("  FAILED:", err)
            log(traceback.format_exc())
            try:
                shot("FAILED_" + re.sub(r"\W+", "_", name)[:30])
            except Exception:
                pass
        running = alive()
        results.append(dict(step=name, ok=ok, error=err, seconds=round(time.time() - t0, 1), app_running=running))
        if not running:
            log("  !! the app isn't running after this step")
    with open(os.path.join(OUT, "logcat.txt"), "w") as f:
        f.write(adb("logcat", "-d", "-v", "threadtime", check=False, timeout=120))
    crash = adb("logcat", "-d", "-b", "crash", check=False)
    with open(os.path.join(OUT, "crash.txt"), "w") as f:
        f.write(crash)
    notes["crash_buffer_lines"] = len([l for l in crash.splitlines() if l.strip()])
    with open(os.path.join(OUT, "summary.json"), "w") as f:
        json.dump(dict(steps=results, notes=notes), f, indent=2)
    log(json.dumps(dict(steps=results, notes=notes), indent=2))


if __name__ == "__main__":
    main()
