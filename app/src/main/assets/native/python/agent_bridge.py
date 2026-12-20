import contextlib
import io
import json
import os
import sys
import threading
import traceback

_LOCK = threading.Lock()
_MAX_OUTPUT_CHARS = 200_000

def _limit(text):
    if len(text) > _MAX_OUTPUT_CHARS:
        return (
            text[:_MAX_OUTPUT_CHARS]
            + "\n...（输出过长，已截断，共 %d 字符）" % len(text)
        )
    return text


class _Tee:
    def __init__(self, buffer, live):
        self._buffer = buffer
        self._live = live
        self.encoding = getattr(buffer, "encoding", "utf-8")

    def write(self, text):
        self._buffer.write(text)
        if text and self._live is not None:
            try:
                self._live.write(text)
                self._live.flush()
            except Exception:
                pass
        return len(text)

    def flush(self):
        self._buffer.flush()
        if self._live is not None:
            try:
                self._live.flush()
            except Exception:
                pass

    def isatty(self):
        return False


def run_script(script, workspace, stream_live=False):
    """在工作区目录内执行脚本，返回包含 stdout/stderr/error 的 JSON 字符串。"""
    stdout = io.StringIO()
    stderr = io.StringIO()
    ok = True
    error = None

    ws = str(workspace).strip() if workspace else ""
    live = (getattr(sys, "__stderr__", None) or sys.stderr) if stream_live else None
    out_target = _Tee(stdout, live) if live is not None else stdout
    err_target = _Tee(stderr, live) if live is not None else stderr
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
            with contextlib.redirect_stdout(out_target), contextlib.redirect_stderr(err_target):
                try:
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
