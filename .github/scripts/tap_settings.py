import re, subprocess, xml.etree.ElementTree as ET
tree = ET.parse('ui.xml')
for node in tree.iter('node'):
    if 'הגדרות' in (node.get('text') or ''):
        m = re.match(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', node.get('bounds'))
        x = (int(m.group(1)) + int(m.group(3))) // 2
        y = (int(m.group(2)) + int(m.group(4))) // 2
        print('tapping settings at', x, y)
        subprocess.run(['adb', 'shell', 'input', 'tap', str(x), str(y)], check=True)
        break
else:
    raise SystemExit('settings button not found in UI dump')
