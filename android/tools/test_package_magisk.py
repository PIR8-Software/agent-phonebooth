import tempfile
import unittest
import zipfile
import stat
from pathlib import Path

from android.tools.package_magisk import build_module


class MagiskModulePackagingTest(unittest.TestCase):
    def test_builds_privileged_system_app_module(self):
        with tempfile.TemporaryDirectory() as temp_dir:
            root = Path(temp_dir)
            apk = root / "agent.apk"
            apk.write_bytes(b"apk-fixture")
            output = root / "module.zip"
            repeat = root / "module-repeat.zip"

            build_module(apk, output, version_name="0.1.4", version_code=5)
            build_module(apk, repeat, version_name="0.1.4", version_code=5)

            self.assertEqual(output.read_bytes(), repeat.read_bytes())

            with zipfile.ZipFile(output) as archive:
                names = set(archive.namelist())
                self.assertIn("module.prop", names)
                self.assertIn("META-INF/com/google/android/update-binary", names)
                self.assertIn("META-INF/com/google/android/updater-script", names)
                self.assertIn("system/priv-app/com.agentphone/app.apk", names)
                self.assertIn("LICENSES/GPL-3.0-only.txt", names)
                self.assertIn("THIRD_PARTY_NOTICES.md", names)
                self.assertEqual(
                    b"apk-fixture",
                    archive.read("system/priv-app/com.agentphone/app.apk"),
                )
                permissions_path = (
                    "system/etc/permissions/privapp-permissions-com.agentphone.xml"
                )
                self.assertIn(permissions_path, names)
                permissions = archive.read(permissions_path).decode()
                self.assertIn("android.permission.CAPTURE_AUDIO_OUTPUT", permissions)
                self.assertIn("android.permission.MODIFY_PHONE_STATE", permissions)
                self.assertNotIn("android.permission.CONTROL_INCALL_EXPERIENCE", permissions)
                installer = archive.getinfo("META-INF/com/google/android/update-binary")
                self.assertEqual(0o755, stat.S_IMODE(installer.external_attr >> 16))
                module_prop = archive.read("module.prop").decode()
                self.assertIn("version=v0.1.4", module_prop)
                self.assertIn("versionCode=5", module_prop)


if __name__ == "__main__":
    unittest.main()
