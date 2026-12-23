import re, subprocess, time, xml.etree.ElementTree as ET

def adb(*a): return subprocess.run(["adb", *a], capture_output=True, text=True)
def dump():
    adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
    adb("pull", "/sdcard/ui.xml", "ui.xml")
    return list(ET.parse("ui.xml").iter("node"))
def tap_text(label):
    for n in dump():
        if label in (n.get("text") or ""):
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds"))
            x = (int(m.group(1)) + int(m.group(3))) // 2
            y = (int(m.group(2)) + int(m.group(4))) // 2
            print("tap", label, x, y); adb("shell", "input", "tap", str(x), str(y)); return True
    print("NOT FOUND", label); return False
def shot(name):
    with open(name, "wb") as f:
        f.write(subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True).stdout)
    print("shot", name)

# grant overlay permission, enable island from settings tab (already open)
adb("shell", "appops", "set", "com.ohadapps.assistant", "SYSTEM_ALERT_WINDOW", "allow")
adb("shell", "input", "swipe", "800", "1400", "800", "500", "300"); time.sleep(1)
tap_text("הפעל אי צף"); time.sleep(2)
adb("shell", "input", "keyevent", "3"); time.sleep(2)  # HOME
shot("island-collapsed.png")
# tap top-center pill to expand
size = adb("shell", "wm", "size").stdout
m = re.search(r"(\d+)x(\d+)", size); w = int(m.group(1)) if m else 2560
print("screen width", w)
adb("shell", "input", "tap", str(w // 2), "90"); time.sleep(2)
shot("island-expanded.png")
nodes = dump()
texts = [(n.get("text") or "") for n in nodes if (n.get("text") or "").strip()]
print("expanded texts:", texts[:15])
edits = [n for n in nodes if n.get("class") == "android.widget.EditText"]
print("edit fields in island:", len(edits))
