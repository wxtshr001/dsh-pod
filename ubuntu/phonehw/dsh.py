"""Call the DSH Go host's existing permission-gated phone services."""

import json
import os
from pathlib import Path
import selectors
import subprocess
from time import monotonic

from .client import PhoneError


class DshPhone:
    """Access the current DSH Go phone relay from its Ubuntu session."""

    _TOOLS = frozenset(("apps", "open", "intent", "calendar_list", "notify", "clipboard", "screen"))

    def __init__(self, *, timeout=45, node="node", relay="/opt/dsh-app/phone/relay.cjs"):
        if timeout <= 0:
            raise ValueError("timeout must be positive")
        self._timeout = timeout
        self._command = (node, relay)

    def tools(self):
        """List script-compatible tools currently offered by this DSH session."""
        return [tool for tool in self._run("tools/list", {})["tools"] if tool["name"] in self._TOOLS]

    def call(self, name, arguments=None):
        """Call one of the native phone tools. DSH Go handles its normal approvals."""
        if name not in self._TOOLS:
            raise ValueError(f"Unsupported DSH phone tool: {name}")
        if arguments is not None and not isinstance(arguments, dict):
            raise ValueError("DSH tool arguments must be a JSON object")
        return self._run("tools/call", {"name": name, "arguments": arguments or {}})

    def _run(self, method, params):
        if not Path(self._command[1]).is_file():
            raise PhoneError("The DSH Go phone relay is unavailable in this Ubuntu session")
        env = os.environ.copy()
        env["NODE_OPTIONS"] = " ".join(option for option in env.get("NODE_OPTIONS", "").split()
                                       if not (option.startswith("--import=") and option.endswith("proot-dns.mjs")))
        with subprocess.Popen(self._command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                              stderr=subprocess.DEVNULL, env=env) as relay:
            try:
                deadline = monotonic() + self._timeout
                with selectors.DefaultSelector() as selector:
                    selector.register(relay.stdout, selectors.EVENT_READ)
                    reader = _Relay(relay, selector, deadline)
                    reader.send("initialize", {
                        "protocolVersion": "2025-06-18",
                        "capabilities": {},
                        "clientInfo": {"name": "phonehw", "version": "1.0.0"},
                    }, 1)
                    reader.result(1)
                    reader.send("notifications/initialized", {})
                    reader.send(method, params, 2)
                    return reader.result(2)
            finally:
                if relay.poll() is None:
                    relay.kill()


class _Relay:
    def __init__(self, relay, selector, deadline):
        self._relay = relay
        self._selector = selector
        self._deadline = deadline
        self._buffer = bytearray()

    def send(self, method, params, request_id=None):
        message = {"jsonrpc": "2.0", "method": method, "params": params}
        if request_id is not None:
            message["id"] = request_id
        self._relay.stdin.write((json.dumps(message, ensure_ascii=True) + "\n").encode("utf-8"))
        self._relay.stdin.flush()

    def result(self, request_id):
        while True:
            offset = self._buffer.find(b"\n")
            if offset >= 0:
                message = json.loads(self._buffer[:offset])
                del self._buffer[:offset + 1]
                if message.get("id") != request_id:
                    continue
                if "error" in message:
                    raise PhoneError(message["error"].get("message", "DSH phone relay error"))
                return message["result"]
            if len(self._buffer) >= 16 * 1024 * 1024:
                raise PhoneError("DSH phone relay reply exceeds 16 MiB")
            if not self._selector.select(max(0, self._deadline - monotonic())):
                raise PhoneError("DSH phone relay timed out")
            chunk = os.read(self._relay.stdout.fileno(), 65536)
            if not chunk:
                raise PhoneError("DSH Go's phone bridge closed before replying")
            self._buffer.extend(chunk)
