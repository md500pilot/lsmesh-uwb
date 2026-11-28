"""Stream validated gateway records to the local Fusion server."""

import sys
import time

import serial


def main(port):
    link = serial.Serial(port=None, baudrate=115200, timeout=0.25)
    link.dtr = False
    link.rts = False
    link.port = port
    with link:
        link.write(b"I")
        deadline = time.monotonic() + 4
        while time.monotonic() < deadline:
            if b"ID LSMESH-05 node_id=5 V7.30.153" in link.readline():
                break
        else:
            raise RuntimeError("USB device did not identify as Fusion gateway 05")

        link.write(b"v")
        print("READY", flush=True)
        while True:
            line = link.readline().strip()
            if line.startswith(b"FUSION_POSE_V1 "):
                print(line.decode("ascii", errors="ignore"), flush=True)


if __name__ == "__main__":
    main(sys.argv[1])
