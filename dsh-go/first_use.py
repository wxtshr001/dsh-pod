"""Assemble a small, offline PhoneHW runtime for a new DSH Pod guest."""
from hashlib import sha256
from io import BytesIO
from pathlib import Path
from tarfile import TarInfo, open as open_tar

HERE = Path(__file__).resolve().parent


def bundle(assets, binaries, *, dex_api=None):
    skill = HERE / "skills/phonehw-native"
    sdk = HERE.parent / "ubuntu"
    files = {
        "base/page": binaries / "page",
        "base/libphonehw.so.3": binaries / "libphonehw.so.3",
        "base/phonehw_plugin.h": sdk / "native/phonehw_plugin.h",
        "python/phonehw/libphonehw.so.3": binaries / "libphonehw.so.3",
        "python/phone_sensors.py": sdk / "phone_sensors.py",
        "bin/phonehw": sdk / "phonehw-cli",
        "share/phonehw.dsh.patch.yml": sdk / "phonehw.dsh.patch.yml",
    }
    if dex_api is not None:
        files["base/dex-sdk/build-dex.sh"] = HERE.parent / "plugins/java/build-dex.sh"
        files["base/dex-sdk/phonehw-api.jar"] = dex_api
    for path in (sdk / "phonehw").glob("*.py"):
        files["python/phonehw/" + path.name] = path
    # Include the exact reviewed source, not a second fork of the Vulkan example.
    gpu = HERE.parent / "plugins/examples/gpu"
    for name in ("plugin.c", "shader_spv.h", "write.comp", "README.md"):
        path = gpu / name
        if not path.is_file() or path.is_symlink():
            raise ValueError(f"missing GPU example: {name}")
        files["skill/examples/gpu/" + name] = path
    for path in skill.rglob("*"):
        rel = path.relative_to(skill)
        if path.is_symlink():
            raise ValueError(f"unexpected Skill link: {rel}")
        if path.is_file() and not any(p.startswith(".") or p in ("node_modules", "__pycache__") for p in rel.parts):
            files["skill/" + rel.as_posix()] = path
    if not {"skill/SKILL.md", "skill/hub/index.mjs", "skill/scripts/plugin.sh",
            "python/phonehw/_ipc.py", "skill/scripts/capabilities.mjs", "skill/scripts/deps.py",
            "skill/references/capabilities.md", "skill/references/hardware-bridge.md",
            "skill/references/dependencies.md", "skill/references/exploration.md",
            "skill/references/streams.md", "skill/references/system-tools.md",
            "skill/references/system-actions.md", "skill/references/models.md"}.issubset(files):
        raise ValueError("incomplete PhoneHW source")
    assets.mkdir(exist_ok=True, parents=True)
    payload = assets / "phonehw-bootstrap.tgz"
    with open_tar(payload, "w:gz") as archive:
        for name, path in sorted(files.items()):
            data = path.read_bytes()
            if path.suffix != ".jar" and name not in ("base/page", "base/libphonehw.so.3", "python/phonehw/libphonehw.so.3"):
                data = data.replace(b"\r\n", b"\n")
            entry = TarInfo(name)
            entry.size = len(data)
            archive.addfile(entry, BytesIO(data))
    digest = sha256(payload.read_bytes()).hexdigest()
    template = (HERE / "phonehw-install.sh").read_text(encoding="utf8")
    (assets / "phonehw-install.sh").write_text(template.replace("@BUNDLE_SHA256@", digest),
                                              encoding="utf8", newline="\n")


def stage_toolchains(root):
    """Include private compiler payloads only in a selected local build's engine layer."""
    runtime = root / "runtime"
    if (root / ".git").exists():
        raise ValueError("refusing to modify a live checkout")
    script = runtime / "build-runtime.sh"
    recipe = runtime / "lib/rtbuild.py"
    inputs = script.read_text(encoding="utf8")
    assembly = recipe.read_text(encoding="utf8")
    marker = '  # -- runtimeVersion: hash of every input + the recipe itself --'
    checksum = '      sha256 "$base"; sha256 "$node"'
    engine = '    # 4. dsh-app overlay (wins over everything above)'
    for source, anchor in [(inputs, marker), (inputs, checksum), (assembly, engine)]:
        if source.count(anchor) != 1:
            raise ValueError("pinned runtime layout changed: " + anchor)
    inputs = inputs.replace(marker, """  unset PHONEHW_ENGINE_TOOLS
  if [[ -n "${PHONEHW_BUNDLED_TOOLS:-}" ]]; then
    PHONEHW_ENGINE_TOOLS=$(mktemp -d "$work/phonehw.XXXXXXXX")
    export PHONEHW_ENGINE_TOOLS
    mkdir -p "$PHONEHW_ENGINE_TOOLS/toolchain"
    tar -xzf "$PHONEHW_BUNDLED_TOOLS/arm.tar.gz" -C "$PHONEHW_ENGINE_TOOLS/toolchain"
    [[ -s "$PHONEHW_ENGINE_TOOLS/toolchain/cc" ]] || die "Missing PhoneHW native compiler wrapper"
    case "${PHONEHW_BUNDLED_PROFILE:-full}" in
      native) ;;
      full)
        tar -xzf "$PHONEHW_BUNDLED_TOOLS/phonehw-java-arm64.tar.gz" -C "$PHONEHW_ENGINE_TOOLS"
        local tool
        for tool in java/build-dex.sh java/phonehw-api.jar java/jdk/bin/javac; do
          [[ -s "$PHONEHW_ENGINE_TOOLS/$tool" ]] || die "Missing PhoneHW tool: $tool"
        done ;;
      *) die "Unknown PhoneHW offline profile" ;;
    esac
  fi

""" + marker).replace(checksum, """      if [[ -n "${PHONEHW_ENGINE_TOOLS:-}" ]]; then
        sha256 "$PHONEHW_BUNDLED_TOOLS/arm.tar.gz"
        if [[ "${PHONEHW_BUNDLED_PROFILE:-full}" == full ]]; then
          sha256 "$PHONEHW_BUNDLED_TOOLS/phonehw-java-arm64.tar.gz"
        fi
      fi
""" + checksum)
    assembly = assembly.replace(engine, """    if os.environ.get("PHONEHW_ENGINE_TOOLS"):
        add_tree(os.environ["PHONEHW_ENGINE_TOOLS"], "opt/dsh-go/phonehw", "bridge",
                 lambda rel, abi, prune: None)

""" + engine)
    script.write_text(inputs, encoding="utf8", newline="\n")
    recipe.write_text(assembly, encoding="utf8", newline="\n")
