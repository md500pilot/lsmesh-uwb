import os
from pathlib import Path
import subprocess

ADB = os.environ.get("LSMESH_ADB", "adb")
S26 = os.environ.get("LSMESH_S26_SERIAL", "")
PEERS = {
    257: ("S21", os.environ.get("LSMESH_S21_SERIAL", ""), "SM-G998U1", "uwb"),
    514: ("S22", os.environ.get("LSMESH_S22_SERIAL", ""), "SM-S908U", "samsunguwb_aosp"),
    771: ("Fold3", os.environ.get("LSMESH_FOLD3_SERIAL", ""), "SM-F926U", "uwb"),
}
OUT = Path(__file__).resolve().parent / "results"


def shell(serial, command, data=None):
    if not serial:
        raise RuntimeError("Set the LSMESH handset serial variables before running.")
    OUT.mkdir(exist_ok=True)
    result = subprocess.run([ADB, "-s", serial, "shell", command], input=data,
                            capture_output=True, timeout=15)
    return result.stdout.decode(errors="replace").strip()
