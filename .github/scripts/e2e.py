import os, re, subprocess, sys, time, xml.etree.ElementTree as ET

KEY = os.environ.get("NVIDIA_API_KEY", "")
if not KEY:
    print("FAIL: NVIDIA_API_KEY env empty (org secret not available to this repo)")
    sys.exit(1)
print(f"key present, length {len(KEY)} (value not printed)")

def adb(*args):
    return subprocess.run(["adb", *args], capture_output=True, text=True)

def dump():
    adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
    adb("pull", "/sdcard/ui.xml", "ui.xml")
    try:
        return list(ET.parse("ui.xml").iter("node"))
    except Exception as e:
        print("dump parse failed", e); return []

def texts(nodes):
    return [(n.get("text") or "") for n in nodes if (n.get("text") or "").strip()]

def tap_node(n):
    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds") or "")
    x = (int(m.group(1)) + int(m.group(3))) // 2
    y = (int(m.group(2)) + int(m.group(4))) // 2
    adb("shell", "input", "tap", str(x), str(y))

def tap_text(label, nodes=None):
    nodes = nodes or dump()
    for exact in (True, False):
        for n in nodes:
            t = n.get("text") or ""
            if (t == label) if exact else (label in t):
                print("tap", label, n.get("bounds")); tap_node(n); return True
    print("NOT FOUND:", label); return False

def tap_first_edit(nodes, bottom=False):
    edits = [n for n in nodes if n.get("class") == "android.widget.EditText"]
    if not edits:
        print("no EditText found"); return False
    # topmost field = API key in settings; bottom-most = message field in
    # chat (the chats-room sidebar search sits above it since 0.9.0)
    edits.sort(key=lambda n: int(re.match(r"\[(\d+),(\d+)\]", n.get("bounds")).group(2)))
    tap_node(edits[-1] if bottom else edits[0]); return True

def type_text(s):
    adb("shell", "input", "text", s.replace(" ", "%s"))

def hide_keyboard():
    adb("shell", "input", "keyevent", "4")  # BACK hides IME
    time.sleep(1)

time.sleep(2)
nodes = dump()
print("initial texts:", texts(nodes)[:10])
if not tap_text("הגדרות", nodes): sys.exit(1)
time.sleep(2)
nodes = dump()
print("settings texts:", texts(nodes)[:10])
if not tap_first_edit(nodes): sys.exit(1)
time.sleep(1)
for attempt in range(3):
    for i in range(0, len(KEY), 10):
        type_text(KEY[i:i+10]); time.sleep(0.4)
    time.sleep(1)
    nodes = dump()
    edits = [n for n in nodes if n.get("class") == "android.widget.EditText"]
    edits.sort(key=lambda n: int(re.match(r"\[(\d+),(\d+)\]", n.get("bounds")).group(2)))
    got = len(edits[0].get("text") or "") if edits else -1
    print(f"key field length {got}, expected {len(KEY)}")
    if got == len(KEY):
        break
    adb("shell", "input", "keyevent", "123")
    adb("shell", "input", "keyevent", *(["67"] * 90))
    time.sleep(1)
hide_keyboard()
adb("shell", "input", "swipe", "800", "1400", "800", "600", "300")
time.sleep(1)
nodes = dump()
print("before save texts:", texts(nodes)[:14])
if not tap_text("שמור", nodes): sys.exit(1)
time.sleep(2)
nodes = dump()
if "שלח" not in texts(nodes):
    print("save did not navigate, retrying")
    hide_keyboard(); time.sleep(1)
    tap_text("שמור")
    time.sleep(2)
nodes = dump()
print("chat texts:", texts(nodes)[:10])
if not tap_first_edit(nodes, bottom=True): sys.exit(1)
time.sleep(1)
msg = "Use the list_apps tool with query set to the Hebrew word for settings, and tell me what you found."
type_text(msg)
time.sleep(1)
hide_keyboard()
nodes = dump()
if not tap_text("שלח", nodes): sys.exit(1)
print("message sent, waiting for reply...")

deadline = time.time() + 240
reply = None
while time.time() < deadline:
    time.sleep(10)
    nodes = dump()
    ts = texts(nodes)
    print("poll texts:", [t[:60] for t in ts])
    if any("שגיאה" in t or "חסר מפתח" in t for t in ts):
        reply = next(t for t in ts if "שגיאה" in t or "חסר מפתח" in t)
        break
    if "עוזר" in ts:
        cands = [t for t in ts if ("com.android.settings" in t or "Settings" in t) and "לא נמצאה" not in t and t != msg]
        if cands:
            reply = max(cands, key=len); break

adb("shell", "input", "keyevent", "4")
time.sleep(2)
with open("e2e-reply.png", "wb") as f:
    f.write(subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True).stdout)

if reply and "שגיאה" not in reply and "חסר מפתח" not in reply:
    print("PASS reply:", reply[:300])
    open("e2e-result.txt", "w").write("PASS\n" + reply)
else:
    print("FAIL reply:", (reply or "timeout, no assistant message")[:300])
    open("e2e-result.txt", "w").write("FAIL\n" + (reply or "timeout"))
    sys.exit(1)
