"""Policy tests for private provisioning; no model payload or actual ADB is used."""
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().with_name("provision-rs1.sh")
PIN = "845f48f7fb2fc642a69c272123485da8cf5034c111bd5d1dbed643ab04cfef58"
WRONG_HASH = "0" * 64


class SpringProvisionTests(unittest.TestCase):
    def setUp(self):
        workspace = tempfile.TemporaryDirectory()
        self.addCleanup(workspace.cleanup)
        root = Path(workspace.name)
        self.pack = root / "fixture.jck"
        self.pack.write_text("this is not a model")
        self.log = root / "adb.log"
        self.env = {
            "PATH": f"{root}:/usr/bin:/bin", "LOCAL_HASH": PIN, "DEVICE_HASH": PIN,
            "ADB_LOG": str(self.log),
            "POCKET_LOCAL_WAKE": "1", "QEMU": "1", "INVENTORY": "",
        }
        sha = root / "sha256sum"
        sha.write_text('#!/bin/sh\nprintf "%s  -\\n" "$LOCAL_HASH"\n')
        sha.chmod(0o755)
        adb = root / "adb"
        adb.write_text('''#!/bin/sh
printf '%s\\n' "$*" >> "$ADB_LOG"
case "$*" in
    "devices -l") printf '%s\\n' "$INVENTORY" ;;
    *"shell getprop ro.kernel.qemu") printf '%s\\n' "$QEMU" ;;
    *"shell -T "*) cat >/dev/null ;;
    *"sha256sum "*) printf '%s  temporary\\n' "$DEVICE_HASH" ;;
esac
''')
        adb.chmod(0o755)

    def provision(self, serial, **values):
        return subprocess.run(
            ["bash", str(SCRIPT), serial, str(self.pack)],
            env={**self.env, **values}, capture_output=True, text=True,
            check=False, timeout=8,
        )

    def commands(self):
        return self.log.read_text() if self.log.exists() else ""

    def test_emulator_requires_emulator_identity(self):
        self.assertNotEqual(self.provision("emulator-5554", QEMU="0").returncode, 0)
        self.assertNotIn("shell -T", self.commands())
        self.assertEqual(self.provision("emulator-5554").returncode, 0)
        self.assertIn("run-as dev.pocket.agent.uipreview mv ", self.commands())

    def test_phone_requires_explicit_opt_in_and_usb_inventory(self):
        self.assertNotEqual(self.provision("OwnerPhone", QEMU="0").returncode, 0)
        self.assertEqual(self.commands(), "")
        config = {"QEMU": "0", "POCKET_PRIVATE_PHONE": "1"}
        self.assertNotEqual(self.provision("OwnerPhone", **config, INVENTORY="OwnerPhone device model:test").returncode, 0)
        self.assertNotIn("shell -T", self.commands())
        self.assertEqual(self.provision("OwnerPhone", **config, INVENTORY="OwnerPhone device usb:1-1 model:test").returncode, 0)
        self.assertIn("-s OwnerPhone shell run-as dev.pocket.agent.uipreview mv ", self.commands())

    def test_ci_markers_cannot_provision(self):
        for marker in ("CI", "GITHUB_ACTIONS", "RUNNER_ENVIRONMENT", "GITLAB_CI", "JENKINS_URL", "BUILDKITE"):
            with self.subTest(marker=marker):
                self.assertNotEqual(self.provision("emulator-5554", **{marker: "true"}).returncode, 0)
                self.assertEqual(self.commands(), "")

    def test_network_addresses_cannot_provision(self):
        self.assertNotEqual(self.provision("192.0.2.1:5555", POCKET_PRIVATE_PHONE="1").returncode, 0)
        self.assertEqual(self.commands(), "")

    def test_wrong_local_digest_rejects_before_device_access(self):
        result = self.provision("emulator-5554", LOCAL_HASH=WRONG_HASH)
        self.assertEqual(result.returncode, 1)
        self.assertIn("Not the pinned Spring pack", result.stderr)
        self.assertEqual(self.commands(), "")

    def test_wrong_device_digest_cleans_temp_file_without_installing(self):
        result = self.provision("emulator-5554", DEVICE_HASH=WRONG_HASH)
        self.assertEqual(result.returncode, 1)
        self.assertIn("Device transfer did not verify", result.stderr)
        self.assertIn("sha256sum no_backup/spring.jck.part.", self.commands())
        self.assertIn("rm -f no_backup/spring.jck.part.", self.commands())
        self.assertNotIn(" mv ", self.commands())


if __name__ == "__main__":
    unittest.main()
