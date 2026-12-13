"""Extract the two public Java interfaces without repackaging the phone JDK."""
from io import BytesIO
import sys
from zipfile import ZipFile

aar, output = sys.argv[1:]
with ZipFile(aar) as bridge, ZipFile(BytesIO(bridge.read("classes.jar"))) as classes:
    entries = [f"io/github/localsensorbridge/{name}.class" for name in ("DexPlugin", "DexSession")]
    interfaces = {entry: classes.read(entry) for entry in entries}
with ZipFile(output, "w") as api:
    for entry, data in interfaces.items():
        api.writestr(entry, data)
