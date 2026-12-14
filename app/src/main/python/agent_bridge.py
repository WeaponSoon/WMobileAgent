import contextlib
import io
import json
import os
import sys
import threading
import traceback

_LOCK = threading.Lock()
_MAX_OUTPUT_CHARS = 200_000

_OS_PROCESS_FUNCS = (
    "system",
    "popen",
    "fork",
    "forkpty",
    "posix_spawn",
    "posix_spawnp",
    "execl",
    "execle",
    "execlp",
    "execlpe",
    "execv",
    "execve",
    "execvp",
    "execvpe",
    "spawnl",
    "spawnle",
    "spawnlp",
    "spawnlpe",
    "spawnv",
    "spawnve",
    "spawnvp",
    "spawnvpe",
    "_exit",
)

_SUBPROCESS_FUNCS = ("Popen", "run", "call", "check_call", "check_output")


def _limit(text):
    if len(text) > _MAX_OUTPUT_CHARS:
        return (
            text[:_MAX_OUTPUT_CHARS]
            + "\n...（输出过长，已截断，共 %d 字符）" % len(text)
        )
    return text


class _ProcessGuard:
    """阻止用户脚本启动外部进程，仅允许进程内执行。"""

    def __init__(self):
        self._saved = []

    def _deny(self, *args, **kwargs):
        raise PermissionError("禁止在 Python 脚本中启动外部进程")

    def __enter__(self):
        for name in _OS_PROCESS_FUNCS:
            if hasattr(os, name):
                self._saved.append((os, name, getattr(os, name)))
                setattr(os, name, self._deny)
        try:
            import subprocess

            for name in _SUBPROCESS_FUNCS:
                if hasattr(subprocess, name):
                    self._saved.append((subprocess, name, getattr(subprocess, name)))
                    setattr(subprocess, name, self._deny)
        except Exception:
            pass
        return self

    def __exit__(self, exc_type, exc, tb):
        for module, name, original in reversed(self._saved):
            try:
                setattr(module, name, original)
            except Exception:
                pass
        return False


def run_script(script, workspace):
    """在工作区目录内执行脚本，返回包含 stdout/stderr/error 的 JSON 字符串。"""
    stdout = io.StringIO()
    stderr = io.StringIO()
    ok = True
    error = None

    ws = str(workspace).strip() if workspace else ""
    with _LOCK:
        old_cwd = None
        path_added = False
        try:
            if ws:
                if not os.path.isdir(ws):
                    raise FileNotFoundError("工作目录不存在：%s" % ws)
                old_cwd = os.getcwd()
                os.chdir(ws)
                if ws not in sys.path:
                    sys.path.insert(0, ws)
                    path_added = True
            namespace = {
                "__name__": "__main__",
                "__file__": os.path.join(ws, "<python_exec>") if ws else "<python_exec>",
                "__package__": None,
            }
            with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
                try:
                    with _ProcessGuard():
                        code = compile(str(script), "<python_exec>", "exec")
                        exec(code, namespace, namespace)
                except BaseException as exc:
                    ok = False
                    error = "%s: %s" % (type(exc).__name__, exc)
                    traceback.print_exc(file=stderr)
        except BaseException as exc:
            if error is None:
                ok = False
                error = "%s: %s" % (type(exc).__name__, exc)
            traceback.print_exc(file=stderr)
        finally:
            if path_added:
                try:
                    sys.path.remove(ws)
                except ValueError:
                    pass
            if old_cwd is not None:
                try:
                    os.chdir(old_cwd)
                except Exception:
                    pass

    result = {
        "ok": ok,
        "stdout": _limit(stdout.getvalue()),
        "stderr": _limit(stderr.getvalue()),
        "error": error,
    }
    return json.dumps(result, ensure_ascii=False)
