import json
import sys


def main():
    raw = sys.stdin.read()
    request = json.loads(raw) if raw.strip() else {}
    import agent_bridge

    result = agent_bridge.run_script(
        str(request.get("script", "")),
        str(request.get("workspace", "")),
        stream_live=True,
    )
    sys.stdout.write(result)
    sys.stdout.flush()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
