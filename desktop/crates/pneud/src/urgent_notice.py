"""Short-lived Wayland view. Only the daemon handles thread links and alert state."""

import base64
import json
import sys
from PyQt6.QtCore import QMargins, QSocketNotifier
from PyQt6.QtGui import QGuiApplication
from PyQt6.QtQml import QQmlApplicationEngine
from PyQt6.QtQuick import QQuickWindow

app = QGuiApplication(["pneu"])
engine = QQmlApplicationEngine()
data = json.loads(sys.stdin.buffer.readline())
qml = data.pop("qml")
data["inset"] = QMargins()
data["warning"] = "data:image/svg+xml;base64," + base64.b64encode(data["warning"].encode()).decode()
engine.setInitialProperties(data)
engine.loadData(qml.encode())
if not engine.rootObjects():
    sys.exit(1)
window = engine.rootObjects()[0]
if not isinstance(window, QQuickWindow):
    sys.exit(1)

# Ask the daemon for room above any other urgent notices.
height = window.height()
sys.stdout.buffer.write(height.to_bytes(2, "big"))
sys.stdout.buffer.flush()
offset = sys.stdin.buffer.read(2)
if len(offset) != 2:
    sys.exit(1)
margin = window.property("popupMargin")
bottom = margin + int.from_bytes(offset, "big")


def fits():
    return window.height() == height and bottom + height <= window.screen().availableGeometry().height() - margin


if not fits():
    sys.exit(1)
window.setProperty("inset", QMargins(0, 0, margin, bottom))


def painted():
    if window.isExposed():
        # Layer Shell can choose a different screen when mapping the window.
        if not fits():
            app.quit()
            return
        window.frameSwapped.disconnect(painted)
        print("R", end="", flush=True)


def finish(open_thread):
    print("O" if open_thread else "D", end="", flush=True)
    app.quit()


# EOF also retires the view if the daemon exits unexpectedly.
pipe = QSocketNotifier(0, QSocketNotifier.Type.Read)
pipe.activated.connect(app.quit)
window.frameSwapped.connect(painted)
window.done.connect(finish)
window.show()
sys.exit(app.exec())
