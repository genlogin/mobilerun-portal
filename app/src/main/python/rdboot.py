"""Nạp gói mã runtime RunDroid (tải từ server theo sha256) và chuyển lời gọi từ Kotlin (RunnerManager.kt).

Gói = thư mục chứa package `app` (đúng mã Python đang chạy trên worker). Đổi phiên bản: chỉ nạp lại khi không còn job
nào chạy; đang có job thì job mới dùng tiếp bản đang nạp (các bản liền nhau tương thích giao thức `runner/*`).
"""
import importlib
import logging
import sys

_mod = None
_sha = None

logging.basicConfig(level=logging.INFO, format="%(name)s: %(message)s")


def load(path, sha):
    global _mod, _sha
    if _mod is not None and (_sha == sha or _mod.running()):
        return _mod
    for name in [k for k in sys.modules if k == "app" or k.startswith("app.")]:
        del sys.modules[name]
    sys.path[:] = [p for p in sys.path if "/rdrunner/" not in str(p)]
    sys.path.insert(0, path)
    importlib.invalidate_caches()
    _mod = importlib.import_module("app.runner.device")
    _sha = sha
    logging.getLogger("rundroid.runner").info("runtime %s loaded", sha[:12])
    return _mod


def deliver(method, params_json):
    return bool(_mod is not None and _mod.deliver(method, params_json))


def on_reconnect():
    if _mod is not None:
        _mod.on_reconnect()


def running():
    return list(_mod.running()) if _mod is not None else []
