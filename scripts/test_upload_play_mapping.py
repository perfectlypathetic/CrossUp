import os
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import upload_play_mapping as uploader


class UploadPlayMappingTests(unittest.TestCase):
    def test_build_mapping_upload_url(self) -> None:
        url = uploader.build_mapping_upload_url("io.github.perfectlypathetic.crossup", "edit-123", 42)
        self.assertEqual(
            url,
            "https://androidpublisher.googleapis.com/upload/androidpublisher/v3/applications/"
            "io.github.perfectlypathetic.crossup/edits/edit-123/apks/42/deobfuscationFiles/proguard"
            "?uploadType=media",
        )

    def test_skips_cleanly_when_unconfigured_and_flag_set(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            mapping = Path(td) / "mapping.txt"
            mapping.write_text("com.example.A -> a:\n", encoding="utf-8")
            with mock.patch.dict(os.environ, {}, clear=True):
                rc = uploader.main([
                    "--package", "io.github.perfectlypathetic.crossup",
                    "--version-code", "7",
                    "--mapping", str(mapping),
                    "--allow-skip-unconfigured",
                ])
            self.assertEqual(rc, 0)

    def test_fails_when_mapping_missing(self) -> None:
        rc = uploader.main([
            "--package", "io.github.perfectlypathetic.crossup",
            "--version-code", "7",
            "--mapping", "/tmp/does_not_exist_crossup_mapping.txt",
            "--allow-skip-unconfigured",
        ])
        self.assertEqual(rc, 1)


if __name__ == "__main__":
    unittest.main()
