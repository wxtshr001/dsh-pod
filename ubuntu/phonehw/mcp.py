"""Expose a fixed set of read-only discovery tools over MCP stdio."""

import json
import sys

from .client import Phone, PhoneError


_TOOLS = {
    "capabilities": ("List the capabilities exposed by the Android bridge.", {}),
    "status": ("Read the phone's battery, thermal and connectivity state.", {}),
    "sensors": ("List the sensors available on this phone.", {}),
    "codecs": ("List the phone's reported Android media codecs.", {}),
    "compute_status": ("Report Android GPU and configured NPU backends.", {}),
    "sample": ("Read a short list of samples from one Android sensor.", {
        "sensor_type": {"type": "string", "maxLength": 64, "default": "accelerometer"},
        "count": {"type": "integer", "minimum": 1, "maximum": 32, "default": 8},
        "hz": {"type": "integer", "minimum": 1, "maximum": 100, "default": 25},
    }),
}
_VERSIONS = ("2025-06-18", "2025-03-26", "2024-11-05")


def _valid_args(args, schema):
    if not isinstance(args, dict) or set(args) - schema.keys():
        return False
    for name, value in args.items():
        spec = schema[name]
        if spec["type"] == "integer":
            if type(value) is not int or not spec["minimum"] <= value <= spec["maximum"]:
                return False
        elif not isinstance(value, str) or not 1 <= len(value) <= spec["maxLength"]:
            return False
    return True


def _handle(message, create_phone):
    if not isinstance(message, dict) or message.get("jsonrpc") != "2.0":
        return {"jsonrpc": "2.0", "id": None, "error": {"code": -32600, "message": "Invalid request"}}
    if "id" not in message:
        return None
    reply = {"jsonrpc": "2.0", "id": message["id"]}
    method = message.get("method")
    params = message.get("params", {})
    if not isinstance(params, dict):
        reply["error"] = {"code": -32602, "message": "Invalid parameters"}
    elif method == "initialize":
        requested = params.get("protocolVersion")
        reply["result"] = {
            "protocolVersion": requested if requested in _VERSIONS else _VERSIONS[0],
            "capabilities": {"tools": {}},
            "serverInfo": {"name": "phonehw", "version": "1.0.0"},
        }
    elif method == "ping":
        reply["result"] = {}
    elif method == "tools/list":
        reply["result"] = {"tools": [
            {"name": name, "description": desc, "annotations": {"readOnlyHint": True},
             "inputSchema": {"type": "object", "properties": schema, "additionalProperties": False}}
            for name, (desc, schema) in _TOOLS.items()
        ]}
    elif method == "tools/call":
        name = params.get("name")
        args = params.get("arguments", {})
        if not isinstance(name, str) or name not in _TOOLS or not _valid_args(args, _TOOLS[name][1]):
            reply["error"] = {"code": -32602, "message": "Unknown tool or invalid arguments"}
        else:
            try:
                result = getattr(create_phone(), name)(**args)
                reply["result"] = {"content": [{"type": "text", "text": json.dumps(result, ensure_ascii=False)}]}
            except (OSError, PhoneError, ValueError) as error:
                reply["result"] = {"content": [{"type": "text", "text": str(error)}], "isError": True}
    else:
        reply["error"] = {"code": -32601, "message": "Method not found"}
    return reply


def serve(*, timeout=45):
    def create_phone():
        return Phone(timeout=timeout)

    for line in sys.stdin:
        try:
            message = json.loads(line)
        except ValueError:
            response = {"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": "Invalid JSON"}}
        else:
            response = _handle(message, create_phone)
        if response is not None:
            print(json.dumps(response, ensure_ascii=True), flush=True)
