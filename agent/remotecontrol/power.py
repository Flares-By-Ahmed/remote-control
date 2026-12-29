"""Remote power actions from the phone (#50): lock, sign out, sleep, restart.

Windows first. Other systems answer POWER_NOT_SUPPORTED.
"""
from __future__ import annotations

import sys

# Actions (T_POWER payload byte).
POWER_LOCK = 1
POWER_SIGNOUT = 2
POWER_SLEEP = 3
POWER_RESTART = 4
POWER_ACTIONS = (POWER_LOCK, POWER_SIGNOUT, POWER_SLEEP, POWER_RESTART)

# Status (T_POWER_RESULT second byte).
POWER_OK = 0
POWER_NOT_SUPPORTED = 1
POWER_FAILED = 2


def _windows_action(action: int) -> bool:
    import ctypes

    if action == POWER_LOCK:
        return bool(ctypes.windll.user32.LockWorkStation())
    if action == POWER_SIGNOUT:
        # EWX_LOGOFF = 0
        return bool(ctypes.windll.user32.ExitWindowsEx(0, 0))
    if action == POWER_SLEEP:
        # SetSuspendState(Hibernate=0, ForceCritical=1, DisableWakeEvent=0)
        return bool(ctypes.windll.powrprof.SetSuspendState(0, 1, 0))
    if action == POWER_RESTART:
        # EWX_REBOOT | EWX_FORCEIFHUNG; needs SeShutdownPrivilege.
        advapi32 = ctypes.windll.advapi32
        kernel32 = ctypes.windll.kernel32
        TOKEN_ADJUST_PRIVILEGES = 0x0020
        TOKEN_QUERY = 0x0008
        SE_PRIVILEGE_ENABLED = 0x00000002

        class LUID(ctypes.Structure):
            _fields_ = [("LowPart", ctypes.c_ulong), ("HighPart", ctypes.c_long)]

        class LUID_AND_ATTRIBUTES(ctypes.Structure):
            _fields_ = [("Luid", LUID), ("Attributes", ctypes.c_ulong)]

        class TOKEN_PRIVILEGES(ctypes.Structure):
            _fields_ = [("PrivilegeCount", ctypes.c_ulong), ("Privileges", LUID_AND_ATTRIBUTES * 1)]

        token = ctypes.c_void_p()
        if kernel32.GetCurrentProcess and advapi32.OpenProcessToken(
            kernel32.GetCurrentProcess(), TOKEN_ADJUST_PRIVILEGES | TOKEN_QUERY, ctypes.byref(token)
        ):
            luid = LUID()
            if advapi32.LookupPrivilegeValueW(None, "SeShutdownPrivilege", ctypes.byref(luid)):
                tp = TOKEN_PRIVILEGES()
                tp.PrivilegeCount = 1
                tp.Privileges[0].Luid = luid
                tp.Privileges[0].Attributes = SE_PRIVILEGE_ENABLED
                advapi32.AdjustTokenPrivileges(token, False, ctypes.byref(tp), 0, None, None)
            kernel32.CloseHandle(token)
        return bool(ctypes.windll.user32.ExitWindowsEx(0x00000002 | 0x00000200, 0))
    return False


def run_power(action: int) -> int:
    """Run one power action. Returns a POWER_* status byte."""
    if action not in POWER_ACTIONS:
        return POWER_FAILED
    if sys.platform != "win32":
        return POWER_NOT_SUPPORTED
    try:
        ok = _windows_action(action)
    except Exception:
        return POWER_FAILED
    return POWER_OK if ok else POWER_FAILED
