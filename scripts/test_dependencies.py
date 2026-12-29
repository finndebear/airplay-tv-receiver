"""Check license inheritance against an isolated Gradle cache."""
import os
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET
from zipfile import ZipFile

inventory = runpy.run_path(str(Path(__file__).with_name("check-dependencies.py")))["inventory"]


class LicenseInventory(unittest.TestCase):
    def test_siblings_share_parent_only_within_one_inventory(self):
        with tempfile.TemporaryDirectory() as temp, patch.dict(os.environ, GRADLE_USER_HOME=temp):
            root = Path(temp)
            apk = root / "receiver.apk"
            with ZipFile(apk, "w"):
                pass
            coords = root / "dependencies.txt"
            coords.write_text("test:first:1\ntest:second:1\n")

            def pom(name, body):
                folder = root / "caches/modules-2/files-2.1/test" / name / "1/hash"
                folder.mkdir(parents=True, exist_ok=True)
                (folder / f"{name}-1.pom").write_text(f"<project>{body}</project>")

            parent = "<parent><groupId>test</groupId><artifactId>base</artifactId><version>1</version></parent>"
            pom("first", parent)
            pom("second", parent)
            for label in ("Original", "Updated"):
                pom("base", f"<licenses><license><name>{label}</name></license></licenses>")
                with patch.object(ET, "parse", wraps=ET.parse) as parse:
                    components, queries = inventory(apk, coords)
                self.assertEqual([c["licenses"] for c in components], [[{"license": {"name": label}}]] * 2)
                self.assertEqual([q["package"]["name"] for q in queries], ["test:first", "test:second"])
                self.assertEqual(parse.call_count, 3)
            pom("base", parent)
            with self.assertRaisesRegex(ValueError, "No license declared"):
                inventory(apk, coords)
