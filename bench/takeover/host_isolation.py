from contextlib import ExitStack, contextmanager
import ctypes
import re
import socket
import subprocess

def samsung_modem_ports():
    result = subprocess.run(
        ['powershell.exe', '-NoProfile', '-NonInteractive', '-Command',
         r"Get-CimInstance Win32_POTSModem -ErrorAction Stop | "
         r"Where-Object { $_.Status -eq 'OK' -and $_.PNPDeviceID -match '^USB\\VID_04E8&' } | "
         r"Select-Object -ExpandProperty AttachedTo"],
        check=True, capture_output=True, text=True,
    )
    ports = result.stdout.split()
    if any(not re.fullmatch(r'COM[1-9]\d*', port) for port in ports):
        raise RuntimeError('Unexpected Samsung USB modem port assignment')
    return tuple(sorted(set(ports)))

@contextmanager
def reserve_com_ports(ports):
    from ctypes import wintypes

    kernel = ctypes.WinDLL('kernel32', use_last_error=True)
    open_port = kernel.CreateFileW
    open_port.argtypes = [wintypes.LPCWSTR, wintypes.DWORD, wintypes.DWORD,
                          ctypes.c_void_p, wintypes.DWORD, wintypes.DWORD, wintypes.HANDLE]
    open_port.restype = wintypes.HANDLE
    kernel.CloseHandle.argtypes = [wintypes.HANDLE]
    invalid = ctypes.c_void_p(-1).value
    with ExitStack() as handles:
        for port in ports:
            path = '\\\\.\\' + port
            handle = open_port(path, 0xC0000000, 0, None, 3, 0, None)
            if handle == invalid:
                raise OSError(ctypes.get_last_error(), 'Could not exclusively reserve ' + port)
            handles.callback(kernel.CloseHandle, handle)
            check = open_port(path, 0xC0000000, 0, None, 3, 0, None)
            if check != invalid:
                kernel.CloseHandle(check)
                raise RuntimeError('A second handle opened for ' + port)
            if ctypes.get_last_error() not in (5, 32):
                raise RuntimeError('Could not confirm a blocked second open for ' + port)
        yield

def adb_listening():
    with socket.socket() as probe:
        probe.settimeout(.2)
        return probe.connect_ex(('127.0.0.1', 5037)) == 0
