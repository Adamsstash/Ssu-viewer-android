"""Synthetic MicroPulse dump (same layout as the tool software's CSV export, made-up numbers) for the emulator test."""
import io, math, os, random, sys, zipfile
from datetime import datetime, timedelta

random.seed(7)
out = sys.argv[1]
SN = "0000"

def pre(kind, dl, colon=True):
    sep = ":," if colon else ":"
    lines = ["MicroPulse", kind, f"Download time{sep} {dl}", f"Software Version{sep} 5.4.7.0", f"Firmware Version{sep} 3.6.6",
             f"Hardware Version{sep} 3.8", f"Tool Serial Number{sep} {SN}", f"Tool UID{sep} 0", f"Mode{sep} MWD"]
    if colon:
        lines += ["Nominal Total Gravity:, 1.000 g", "Nominal Dip Angle:, 62.930 deg", "Nominal Magnetic Field:, 0.491 gauss",
                  "Operator:, ", "Job:, ,Run:, ", "Comments:, "]
    return lines

def stamp(t): return t.strftime("%m/%d/%Y %H:%M:%S")

t0 = datetime(2026, 9, 16, 9, 56, 24)
files = {}

# continuous measurements, every 10 s, with a reboot that writes 01/01/2023 rows before the clock is set
rows = pre("Continuous_meas Log", "10/11/2026 13:23:47")
rows.append("Clock Ticks (ms),Timestamp,Continuous Inclination (degrees),Debug Z-Inclination (degrees),Continuous Azimuth (degrees),"
            "Average RPM (RPM),Minimum RPM (RPM),Maximum RPM (RPM),Average Gyro RPM (RPM),Average Gravity Toolface (degrees),"
            "Average Magnetic Toolface (degrees),Lateral Standard Deviation (g RMS),Axial Standard Deviation (g RMS),Internal Flow State,External/GPIO Flow State")
ticks = 10000
for i in range(400):
    if i == 150:
        for k in range(3):
            rows.append(f"{10000 * (k + 1)},01/01/2023 00:00:{10 * (k + 1):02d},45.00,45.00,120.00,0,0,0,0,0,0,0.00,0.00,0,0")
        ticks = 40000
    t = t0 + timedelta(seconds=10 * i)
    inc = 45 + 10 * math.sin(i / 60)
    rpm = max(0, 60 + 40 * math.sin(i / 25))
    rows.append(f"{ticks},{stamp(t)},{inc:.2f},{inc:.2f},{120 + 5 * math.sin(i / 40):.2f},{rpm:.6f},{rpm * 0.8:.6f},{rpm * 1.2:.6f},0.000000,"
                f"{(i * 7) % 360:.2f},{(i * 7 + 150) % 360:.2f},{0.2 + 0.1 * math.sin(i / 9):.2f},{0.1:.2f},{1 if 50 < i < 380 else 0},0")
    ticks += 10000
files["CONTINUOUS_MEAS_20261011132347.csv"] = "\r\n".join(rows) + "\r\n"

# gamma: the header names 16 rotation sectors the early rows don't fill
rows = pre("Gamma Log", "10/11/2026 13:27:03") + ["Gamma 1 API Scale: 0", "Gamma 2 API Scale: 0"]
rows.append("Clock Ticks (ms),Timestamp,Gamma1 (API/CPS),Gamma2 (API/CPS),Gamma3 (API/CPS)," +
            ",".join(f"Rotation Gamma Sector {k} (CPS/sector)" for k in range(1, 17)) + ",AziGamma Survey Toolface Offset (degrees)")
for i in range(300):
    t = t0 + timedelta(seconds=10 * i)
    g = 40 + 30 * math.sin(i / 30) + random.random() * 5
    base = f"{10000 * (i + 1)},{stamp(t)},{g:.2f},{g * 0.98:.2f},{g * 1.01:.2f}"
    if i < 120:
        rows.append(base)
    else:
        rows.append(base + "," + ",".join(f"{g / 16 + random.random():.2f}" for _ in range(16)) + ",")
files["GAMMA_20261011132703.csv"] = "\r\n".join(rows) + "\r\n"

# voltages: rows end with empty fields
rows = pre("Voltages Log", "10/11/2026 13:14:11")
rows.append("Clock Ticks (ms),Timestamp,Battery 1 Mean (V),Battery 1 Min (V),Battery 1 Max (V),Battery 2 Mean (V),"
            "CPU Temperature (celcius),ADC Temperature (mV),Hardware RTC Time")
for i in range(200):
    t = t0 + timedelta(seconds=60 * i)
    v = 28.6 - i * 0.002
    rows.append(f"{60000 * (i + 1)},{stamp(t)},{v:.2f},{v - 0.3:.2f},{v + 0.05:.2f},{v - 0.1:.2f},{30 + i * 0.05:.2f},1890.5,,,,,,")
files["VOLTAGES_20261011131411.csv"] = "\r\n".join(rows) + "\r\n"

# telemetry: one row per value sent up hole
rows = pre("Telem Log", "10/11/2026 13:26:01")
rows.append("Timestamp,Telem Variable,Value,Bitstream,Telemetered Value ")
rows.append("01/01/2023 00:00:00,Flow,0")
rows.append("01/01/2023 00:00:00,String Msg,SSq1:Inc:12:P Azm:12:P temp:8:p batv:6:p")
t = t0
for k in range(6):
    t += timedelta(seconds=40)
    for name, val in [("Sync", 1), ("Telemetry Survey Sequence ID", 1), ("Inclination", 45 + k), ("Azimuth", 120 + k * 0.5),
                      ("Tool Temperature", 60 + k * 2), ("Battery Voltage", 28.5 - k * 0.01)]:
        rows.append(f"{stamp(t)},{name},{val:.2f},0b1010,{val + 0.01:.6f}")
    rows.append(f"{stamp(t)},Flow,1")
    for j in range(40):
        t += timedelta(seconds=8)
        name = "Corrected Gamma" if j % 4 == 3 else "Toolface"
        val = (40 + 20 * math.sin(j / 5)) if name == "Corrected Gamma" else (j * 23 + k * 40) % 360
        rows.append(f"{stamp(t)},{name},{val:.2f},0b11011,{val + 0.2:.6f}")
files["TELEM_20261011132601.csv"] = "\r\n".join(rows) + "\r\n"

# configuration changes: a list of settings
rows = pre("Config Log", "10/11/2026 13:23:57")
rows.append("Clock Ticks (ms),Timestamp,Config Item,Value,Index")
for k, (name, val) in enumerate([("Can Baud", 1), ("Pulse Width ms1", 600), ("SSq Id", "2,1"), ("Flow Dwnlk Enable", 1),
                                  ("Inclination Threshold", 7), ("Grav Tolerance", 0.005), ("Nominal Dip", 62.93), ("Gamma Api", 0.5),
                                  ("Toolface Offset", 276.83)]):
    rows.append(f"{28000 + k * 100},{stamp(t0 + timedelta(seconds=k))},{name},{val}")
files["CONFIG_20261011132357.csv"] = "\r\n".join(rows) + "\r\n"

# system events
rows = pre("System Log", "10/11/2026 13:08:03")
rows.append("Clock Ticks (ms),Timestamp,System Event,Other Info")
rows += ["11,01/01/2023 00:00:00,System Boot,Hardware Version: 3.8 - Firmware Version: 3.6.6",
         "22829,01/01/2023 00:00:22,Datetime updated by CAN,New Datetime: 09/16/2026 09:56:24",
         f"23489,{stamp(t0)},Configuration Software Connected,", f"30000,{stamp(t0 + timedelta(minutes=5))},Flow State High,"]
files["SYSTEM_20261011130803.csv"] = "\r\n".join(rows) + "\r\n"

# lifetime environment: histograms written across the page, windows-1252 with a no-break space
env = pre("ENVIRONMENT Log", "10/11/2026 13:07:58", colon=False) + ["Tracking Data Level: Lifetime", "Nominal Total Gravity: 1.000",
      "Nominal Dip Angle: 62.930", "Nominal Magnetic Field: 0.491", "Operator: ", "Job: ", "Run: ", "Comments: ", "", ""]
tb = list(range(-20, 225, 5))[:49] + [">220"]
tv = [0, 0, 0, 0, 10, 50, 300, 900, 2000, 4000, 9000, 12000, 9000, 7000, 6500, 6000, 5000, 4000, 3500, 3000, 2600, 2400, 2200,
      2000, 1800, 1500, 1200, 900, 700, 500, 300, 200, 120, 80, 40, 20, 10, 5, 2, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0]
env += ["Temperature Max Value [C],  151.2", "Temperature Histogram bins [C]," + ",".join(map(str, tb)),
        "Temperature Histogram values [min]," + ",".join(map(str, tv)) + ",",
        "Shock Max Value [G],  133.0G", "Shock Total Counts,51234",
        "Shock Histogram Radial bins [G]," + ",".join(str(b) for b in range(15, 125, 5)) + ",",
        "Shock Histogram Radial values [count]," + ",".join(str(v) for v in [3, 30000, 12000, 5000, 2000, 900, 500, 300, 200, 100, 50, 30, 20, 10, 5, 4, 3, 2, 1, 1, 1, 0, 1, 1, 0, 1] + [0] * 12) + ",",
        "Shock Histogram Axial bins [G]," + ",".join(str(b) for b in range(15, 125, 5)) + ",",
        "Shock Histogram Axial values [count]," + ",".join(str(v) for v in [200, 500, 300, 100, 50, 20, 10, 5, 2, 1] + [0] * 28) + ",",
        "Vibration Max Value [G rms],  12.5G",
        "Vibration Histogram Radial bins [G rms]," + ",".join(str(b) for b in range(5, 65, 5)) + ",",
        "Vibration Histogram Radial values [Minutes],400,30,2,0,0,0,0,0,0,0,0,0,",
        "Vibration Histogram Axial bins [G rms]," + ",".join(str(b) for b in range(5, 65, 5)) + ",",
        "Vibration Histogram Axial values [Minutes],12,0,0,0,0,0,0,0,0,0,0,0,",
        "Flow On Time [Minutes],50321.5", "Flow Off Time [Minutes],61234.0"]
env_bytes = ("\r\n".join(env) + "\r\n").encode("cp1252")

zbuf = io.BytesIO()
with zipfile.ZipFile(zbuf, "w", zipfile.ZIP_DEFLATED) as z:
    z.writestr("MicroPulse/", "")
    for name, text in files.items():
        z.writestr(f"MicroPulse/MicroPulse_{SN}_{name}", text.encode("utf-8"))
        z.writestr(f"MicroPulse/MicroPulse_{SN}_{name[:-4]}.raw", bytes(random.getrandbits(8) for _ in range(600)))
    z.writestr(f"MicroPulse/MicroPulse_{SN}_ENVIRONMENT_LIFETIME_20261011130758.csv", env_bytes)
    z.writestr(f"MicroPulse/MicroPulse_{SN}_ENVIRONMENT_LIFETIME_20261011130758.raw", bytes(random.getrandbits(8) for _ in range(645)))
open(out, "wb").write(zbuf.getvalue())
print("wrote", out, len(zbuf.getvalue()), "bytes")
