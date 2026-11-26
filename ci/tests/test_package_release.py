import importlib.util
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location("package_release", Path(__file__).parents[1] / "package_release.py")
release = importlib.util.module_from_spec(spec)
spec.loader.exec_module(release)


class ReleaseArtifactTest(unittest.TestCase):
    def certificates(self, signer=release.EXPECTED_SIGNER):
        return f"Signer #1 certificate SHA-256 digest: {signer}\n"

    def badging(self, package=release.EXPECTED_PACKAGE, code="42", version=release.EXPECTED_VERSION):
        return f"package: name='{package}' versionCode='{code}' versionName='{version}'\n"

    def test_exact_production_identity_and_pipeline_name(self):
        self.assertEqual("WearTAK-Plugin-Somewear-5.9.0-p42.apk",
                         release.verify_metadata(self.certificates(), self.badging(), "42"))

    def test_debug_or_unknown_signer_rejected(self):
        with self.assertRaisesRegex(ValueError, "production signer"):
            release.verify_metadata(self.certificates("0" * 64), self.badging(), "42")

    def test_multiple_or_absent_signers_rejected(self):
        for certificates in ("", self.certificates() + self.certificates()):
            with self.assertRaises(ValueError):
                release.verify_metadata(certificates, self.badging(), "42")

    def test_wrong_package_version_and_pipeline_code_rejected(self):
        for badging in (self.badging(package="other"), self.badging(code="1"),
                        self.badging(version="5.8.4-dev"), self.badging(version="other"), ""):
            with self.assertRaises(ValueError):
                release.verify_metadata(self.certificates(), badging, "42")

    def test_debuggable_build_rejected_even_with_production_certificate(self):
        with self.assertRaisesRegex(ValueError, "Debuggable"):
            release.verify_metadata(self.certificates(), self.badging() + "application-debuggable\n", "42")

    def test_invalid_pipeline_version_codes_rejected(self):
        for code in ("", "0", "-1", "x", "42/evil", "2147483648"):
            with self.assertRaisesRegex(ValueError, "pipeline"):
                release.verify_metadata(self.certificates(), self.badging(), code)
