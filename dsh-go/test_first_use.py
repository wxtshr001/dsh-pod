"""Exercise the actual bootstrap payload without a device or a preconfigured guest."""
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

from prepare_source import BASE
from first_use import bundle, stage_toolchains

HERE = Path(__file__).resolve().parent


class BuildDefaults(unittest.TestCase):
    def test_offline_tools_by_build_mode(self):
        script = (HERE / "build-local.sh").read_text()
        selection = script[script.index("unset PHONEHW_BUNDLED_TOOLS"):].split("esac", 1)[0] + "esac"
        pack = script[script.index('if [[ "$tools" != base ]]; then'):script.index('cd "$host"')]
        for mode, override, expected, calls in [
            ("debug", "", "full", ["build.sh", "package.sh"]),
            ("debug", "base", "base", []),
            ("debug", "native", "native", ["build.sh"]),
            ("debug", "full", "full", ["build.sh", "package.sh"]),
            ("release", "", "base", []),
            ("release", "full", "blocked", []),
            ("release", "native", "blocked", []),
            ("debug", "invalid", "blocked", []),
        ]:
            with self.subTest(mode=mode, override=override):
                result = subprocess.run(
                    ["bash", "-ec", 'bash() { printf "%s\\n" "${1##*/}"; }\n' + selection +
                     "\n" + pack + 'printf "%s\\n" "${PHONEHW_BUNDLED_PROFILE:-base}"'],
                    env=dict(os.environ, mode=mode, DSH_POD_TOOLS=override, ANDROID_HOME="/test/sdk"),
                    capture_output=True, text=True)
                if expected == "blocked":
                    self.assertEqual(result.returncode, 2)
                    self.assertEqual(result.stdout, "")
                else:
                    self.assertEqual(result.returncode, 0, result.stderr)
                    self.assertEqual(result.stdout.splitlines(), calls + [expected])


    @unittest.skipIf(os.name == "nt", "requires Bash and GNU realpath")
    def test_native_toolchain_requires_target_sysroot_before_fetch(self):
        with tempfile.TemporaryDirectory() as tmp:
            missing = Path(tmp) / "incomplete-sysroot"
            result = subprocess.run(["bash", HERE.parent / "plugins/toolchain/build.sh"],
                env=dict(os.environ, NDK_SYSROOT=str(missing)), capture_output=True, text=True)
            self.assertEqual(result.returncode, 2)
            self.assertIn(str(missing / "usr/include/stdio.h"), result.stderr)


class FirstUse(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.guest = self.root / "guest"
        self.home = self.guest / "root"
        self.home.mkdir(parents=True)
        self.assets = self.root / "assets"
        self.binaries = self.root / "build"
        self.binaries.mkdir()
        for f in ["page", "libphonehw.so.3"]:
            (self.binaries / f).write_bytes(b"test client")
        self.skill = self.home / ".dsh/skills/phonehw-native"
        self.base = self.guest / "opt/phonehw"
        self.prepare()

    def prepare(self):
        bundle(self.assets, self.binaries)
        # Redirect absolute guest paths in a disposable copy only.
        self.script = (self.assets / "phonehw-install.sh").read_text(encoding="utf8")
        self.payload = self.assets / "phonehw-bootstrap.tgz"

    def install(self, ok=True):
        program = self.script.split("<<'PY'\n", 1)[1].rsplit("\nPY", 1)[0]
        program = program.replace("Path('/opt/phonehw')", repr_path(self.base)).replace(
            "Path('/usr/local/bin')", repr_path(self.guest / "usr/local/bin"))
        result = subprocess.run([sys.executable, "-I", "-", str(self.payload)], input=program,
                                env=dict(os.environ, HOME=str(self.home), USERPROFILE=str(self.home)),
                                capture_output=True, text=True)
        self.assertEqual(result.returncode == 0, ok, result.stderr)
        return result

    @unittest.skipUnless(os.name == "posix" and shutil.which("node"), "guest shell and node")
    def test_toolchain_activation_and_custom_install(self):
        self.install()
        script = self.root / "plugin.sh"
        tools = self.guest / "opt/dsh-go/phonehw"
        token = self.guest / "token"
        token.write_bytes(b"fake")
        script.write_text((self.skill / "scripts/plugin.sh").read_text()
                          .replace("/opt/phonehw", str(self.base))
                          .replace("/opt/dsh-go/phonehw", str(tools))
                          .replace("/.phonehw-page-token", str(token)))
        check = ["sh", str(script), "doctor", "native"]
        self.assertNotEqual(subprocess.run(check, capture_output=True).returncode, 0)
        self.assertFalse((self.base / "toolchain").is_symlink())
        (tools / "toolchain").mkdir(parents=True)
        # Fixture compiler: emit an ELF header with a controlled ABI through the same -o argument.
        compiler = """#!/bin/sh
while [ "$1" != -o ]; do shift; done
node -e 'const b=Buffer.alloc(64); b.writeUInt32BE(0x7f454c46,0); b[4]=2; b[5]=1;
b.writeUInt16LE(3,16); b.writeUInt16LE(MACHINE,18);
require("node:fs").writeFileSync(process.argv[1],b)' "$2"
"""
        (tools / "toolchain/cc").write_text(compiler.replace("MACHINE", "183"))
        expected = b"Native C compilation verified: ARM64 ELF .so"
        self.assertEqual(subprocess.check_output(check).strip(), expected)
        self.assertEqual(subprocess.check_output(check).strip(), expected)
        self.assertFalse((self.base / "java").exists())
        (self.base / "toolchain").unlink()
        (self.base / "toolchain").mkdir()
        local = self.base / "toolchain/cc"
        local.write_text(compiler.replace("MACHINE", "62"))
        wrong_abi = subprocess.run(check, capture_output=True)
        self.assertNotEqual(wrong_abi.returncode, 0)
        self.assertIn(b"did not produce an ARM64 ELF", wrong_abi.stderr)
        self.assertFalse((self.base / "toolchain").is_symlink())
        local.write_text("echo compiler-version-only")
        self.assertNotEqual(subprocess.run(check, capture_output=True).returncode, 0)

    @unittest.skipUnless(os.environ.get("DSH_POD_UPSTREAM"), "requires pinned upstream")
    def test_optional_tools_invalidate_runtime_and_use_engine_layer(self):
        runtime = self.root / "runtime"
        (runtime / "lib").mkdir(parents=True)
        for path in ("build-runtime.sh", "lib/rtbuild.py"):
            (runtime / path).write_bytes(subprocess.check_output([
                "git", "-C", os.environ["DSH_POD_UPSTREAM"], "show",
                f"{BASE}:runtime/{path}"]))
        stage_toolchains(self.root)
        recipe = (runtime / "lib/rtbuild.py").read_text(encoding="utf8")
        compile(recipe, "rtbuild.py", "exec")
        self.assertIn('"opt/dsh-go/phonehw"', recipe)
        script = (runtime / "build-runtime.sh").read_text(encoding="utf8")
        self.assertIn('sha256 "$PHONEHW_BUNDLED_TOOLS/arm.tar.gz"', script)
        self.assertIn('sha256 "$PHONEHW_BUNDLED_TOOLS/phonehw-java-arm64.tar.gz"', script)
        if os.name == "posix":
            subprocess.run(["bash", "-n", runtime / "build-runtime.sh"], check=True)
            # Invoke the real staged archive-selection stanza with stale Java data beside the C kit.
            parts = self.root / "bundled"
            parts.mkdir()
            source = self.root / "mock-tools"
            (source / "java/jdk/bin").mkdir(parents=True)
            (source / "cc").write_text("mock compiler")
            for path in ("java/build-dex.sh", "java/phonehw-api.jar", "java/jdk/bin/javac"):
                (source / path).write_text("mock Java tool")
            subprocess.run(["tar", "-czf", parts / "arm.tar.gz", "-C", source, "cc"], check=True)
            subprocess.run(["tar", "-czf", parts / "phonehw-java-arm64.tar.gz", "-C", source, "java"], check=True)
            begin = script.index("  unset PHONEHW_ENGINE_TOOLS")
            end = script.index("  # -- runtimeVersion:", begin)
            body = 'run() {\n' + script[begin:end] + '\nfind "$PHONEHW_ENGINE_TOOLS" -type f -printf "%P\\n" | sort; }; run'
            for profile, expected in [("native", ["toolchain/cc"]),
                    ("full", ["java/build-dex.sh", "java/jdk/bin/javac", "java/phonehw-api.jar", "toolchain/cc"])]:
                with self.subTest(profile=profile):
                    files = subprocess.check_output(["bash", "-ec", body], text=True, env=dict(
                        os.environ, work=str(self.root), PHONEHW_BUNDLED_TOOLS=str(parts),
                        PHONEHW_BUNDLED_PROFILE=profile)).splitlines()
                    self.assertEqual(files, expected)


    def test_clean_install_retry_and_upgrade(self):
        self.install()
        for p in ["page", "libphonehw.so.3", "phonehw_plugin.h"]:
            self.assertTrue((self.base / p).is_file())
        self.assertTrue((self.skill / "hub/index.mjs").is_file())
        for name in ("scripts/plugin.sh", "scripts/capabilities.mjs", "references/capabilities.md",
                     "references/hardware-bridge.md", "assets/webcamera/ui.js", "scripts/deps.py",
                     "references/streams.md", "references/system-actions.md", "references/system-tools.md",
                     "references/dependencies.md", "references/models.md", "references/exploration.md",
                     "examples/gpu/plugin.c", "examples/gpu/shader_spv.h", "examples/gpu/write.comp",
                     "examples/gpu/README.md"):
            self.assertTrue((self.skill / name).is_file(), name)
        self.assertTrue((self.guest / "usr/local/bin/phonehw").is_file())
        page = self.base / "page"
        modified = page.stat().st_mtime_ns
        self.install()
        self.assertEqual(modified, page.stat().st_mtime_ns)
        page.unlink()
        self.install()
        self.assertTrue(page.exists())
        (self.binaries / "page").write_bytes(b"updated")
        self.prepare()
        self.install()
        self.assertEqual(page.read_bytes(), b"updated")

    def test_conflict_preserves_user_files(self):
        self.install()
        custom = self.skill / "SKILL.md"
        custom.write_bytes(b"user edits")
        (self.binaries / "page").write_bytes(b"updated")
        self.prepare()
        self.install(False)
        self.assertEqual(custom.read_bytes(), b"user edits")
        self.assertEqual((self.base / "page").read_bytes(), b"test client")

    def test_bad_digest_does_not_install(self):
        self.payload.write_bytes(self.payload.read_bytes() + b"tamper")
        self.install(False)
        self.assertFalse(self.skill.exists())

    @unittest.skipIf(os.name == "nt", "POSIX guest permissions")
    def test_no_link_escape_or_implicit_toolchain(self):
        outside = self.root / "elsewhere"
        outside.mkdir()
        (self.home / ".dsh").symlink_to(outside, target_is_directory=True)
        self.install(False)
        self.assertEqual(list(outside.iterdir()), [])

    @unittest.skipUnless(os.name == "posix" and shutil.which("node"), "guest shell and node")
    def test_create_web_tool_without_compilers(self):
        script = self.script.replace("Path('/opt/phonehw')", repr_path(self.base)).replace(
            "Path('/usr/local/bin')", repr_path(self.guest / "usr/local/bin"))
        env = dict(os.environ, HOME=str(self.home))
        subprocess.run(["sh", "-s", str(self.payload)], input=script, text=True, env=env, check=True)
        cmd = ["sh", str(self.skill / "scripts/plugin.sh")]
        subprocess.run(cmd + ["new", "counter", "Counter", "web"], cwd=self.home, env=env, check=True)
        project = self.home / "apps/counter"
        for op in ("build", "check"):
            subprocess.run(cmd + [op], cwd=project, env=env, check=True)
        self.assertFalse((self.base / "java").exists())
        self.assertFalse((self.base / "toolchain").exists())


def repr_path(path):
    return "Path(" + repr(str(path)) + ")"


if __name__ == "__main__":
    unittest.main()
