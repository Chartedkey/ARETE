"""Exercise the emulator UI with synthetic data from the published build and Android tests."""

import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

PACKAGE = "io.github.chartedkey.arete.research"
UI = "/sdcard/arete-training-smoke.xml"


def adb(*args, binary=False):
    return subprocess.check_output(["adb", *args], timeout=25, text=not binary)


def launch():
    adb("shell", "am", "force-stop", PACKAGE)
    adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/.MainActivity")


def visible_nodes():
    adb("shell", "uiautomator", "dump", UI)
    return list(ET.fromstring(adb("exec-out", "cat", UI)).iter("node"))


def find(label, prefix=False):
    for _ in range(10):
        try:
            nodes = visible_nodes()
        except (ET.ParseError, subprocess.CalledProcessError):
            time.sleep(1)
            continue
        for node in nodes:
            text = node.attrib.get("text", "")
            # Compose can expose the text of a clickable row as one accessibility node.
            fields = re.split(r", |\n", text)
            if text == label or label in fields or prefix and text.startswith(label):
                return node
        time.sleep(1)
    print(f"::error::Synthetic Android screen missing expected label {label!r}", flush=True)
    raise RuntimeError(f"Emulator UI did not show {label!r}")


def tap_node(node):
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.attrib["bounds"]))
    adb("shell", "input", "tap", str((x1+x2)//2), str((y1+y2)//2))


def tap(label, prefix=False):
    tap_node(find(label, prefix))


def seed_previous_version():
    launch()
    tap("Добавить демо-источник")
    tap("Демо 1")
    find("Демо 1 · ", prefix=True)
    tap("Сравнение")
    # Check that the seeded physiological measurement is readable before updating.
    find("37 мс")
    adb("shell", "am", "force-stop", PACKAGE)


def verify_migrated_history():
    launch()
    find("Демо 1 · ", prefix=True)
    tap("Сравнение")
    find("37 мс")
    launch()


def capture_training(output):
    output.mkdir(parents=True, exist_ok=True)
    launch()
    tap("Тренировки")
    find("Загрузка истории")
    find("Синтетический пример")
    (output / "training-history.png").write_bytes(adb("exec-out", "screencap", "-p", binary=True))
    tap("Открыть тренировку")
    find("Обработка оригинала · доступно")
    (output / "training-activity.png").write_bytes(adb("exec-out", "screencap", "-p", binary=True))


def capture_google_health(output):
    launch()
    tap("Google Health · Fitbit")
    tap("Диагностический Bearer")
    find("Временная диагностика")
    (output / "google-health-diagnostic.png").write_bytes(adb("exec-out", "screencap", "-p", binary=True))


def capture_dashboard(output):
    output.mkdir(parents=True, exist_ok=True)
    launch()
    find("Настроить сбор")
    find("7 ч 24 мин")
    (output / "overview.png").write_bytes(adb("exec-out", "screencap", "-p", binary=True))
    tap("Настроить сбор")
    find("Фоновый сбор")
    (output / "schedule.png").write_bytes(adb("exec-out", "screencap", "-p", binary=True))
    tap("Отмена")
    tap("Сравнение")
    find("7 ч 39 мин")
    (output / "comparison.png").write_bytes(adb("exec-out", "screencap", "-p", binary=True))
    find("Дней с данными · 7 из 7")
    tap("14 дн.")
    find("Дней с данными · 7 из 14")
    tap("Ночь и пульс")
    find("Общих окон · 108 из 108")
    (output / "night.png").write_bytes(adb("exec-out", "screencap", "-p", binary=True))
    tap("Закрыть")
    find("Дней с данными · 7 из 14")
    tap("7 ч 39 мин")
    find("Среднее · общих дней 6 из 14")
    (output / "trend.png").write_bytes(adb("exec-out", "screencap", "-p", binary=True))


if __name__ == "__main__":
    action = sys.argv[1]
    if action == "seed":
        seed_previous_version()
    elif action == "verify":
        verify_migrated_history()
    elif action == "dashboard":
        output = Path(sys.argv[2])
        try:
            capture_dashboard(output)
        except Exception as error:
            print(f"::error::Dashboard capture failed ({type(error).__name__})", flush=True)
            (output / "dashboard-failure.png").write_bytes(adb("exec-out", "screencap", "-p", binary=True))
            raise
    elif action == "capture":
        output = Path(sys.argv[2])
        capture_training(output)
        capture_google_health(output)
    else:
        raise SystemExit("Expected seed, verify, or capture")
