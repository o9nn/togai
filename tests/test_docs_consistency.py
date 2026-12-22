"""Phase 6.2: documentation that is checked against the code it describes.

These tests fail when the documentation drifts from the repository:

* every relative link in a project document resolves to a tracked file or directory;
* every file a document names in backticks (``Foo.kt``, ``scripts/x.py``) exists, unless it is a
  deliberate historical mention listed in ``HISTORICAL_MENTIONS`` with the reason;
* every row of the tensor-signature table in the Phase 6 document matches a tensor signature
  declared in the Kotlin source.

Out of scope: ``.github/agents/`` (agent prompts that describe other repositories), ``archive/``
(superseded reports kept as written) and generated or vendored trees.
"""

import os
import posixpath
import re
import subprocess
import unittest

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

EXCLUDED_PREFIXES = (".github/agents/", "archive/", "ref/", "src/smali", "node_modules/")

FIREBASE_REMOVED = "a past report of the Firebase setup, which was later removed from the app"

# Files named on purpose although they no longer exist, mapped to why the mention stays.
HISTORICAL_MENTIONS = {
    (
        "docs/BUILD_STATUS.md",
        "cognitive/extensions/Phase7Extensions.kt",
    ): "records that this unused file was removed",
    (
        "app/src/main/cpp/PHASE3_IMPLEMENTATION_REPORT.md",
        "KERNEL_FUNCTION_MANIFEST.md",
    ): "refers to the manifest in the external Echo.Kern project",
    ("docs/reports/ANALYSIS_REPORT.md", "app/google-services.json"): FIREBASE_REMOVED,
    ("docs/reports/FINAL_SUMMARY_REPORT.md", "google-services.json"): FIREBASE_REMOVED,
    ("docs/reports/REPAIR_COMPLETION_REPORT.md", "google-services.json"): FIREBASE_REMOVED,
    ("docs/reports/REPAIR_COMPLETION_REPORT.md", "app/google-services.json"): FIREBASE_REMOVED,
    (
        "docs/reports/REPAIR_COMPLETION_REPORT.md",
        "TogaiFirebaseMessagingService.kt",
    ): FIREBASE_REMOVED,
}

PHASE6_DOC = "docs/PHASE6_RIGOROUS_TESTING_DOCUMENTATION.md"

CODE_REF = re.compile(r"`([\w./-]+\.(?:kt|kts|py|md|sh|yml|yaml|json|toml))`")
LINK = re.compile(r"\]\((?!https?:|#|mailto:)([^)#\s]+)")
DECLARED_SIGNATURE = re.compile(r"[Tt]ensor [Ss]ignature[^\[\n]*\[([^\]\n]+)\]")
TABLE_ROW = re.compile(r"^\|\s*(Phase \d+)\s*\|\s*\[([^\]]+)\]\s*\|", re.M)


def tracked_files():
    out = subprocess.run(
        ["git", "-C", REPO, "ls-files"], capture_output=True, text=True, check=True
    ).stdout
    return [f for f in out.splitlines() if f]


def read(path):
    with open(os.path.join(REPO, path), encoding="utf-8", errors="replace") as fh:
        return fh.read()


def signature(text):
    return tuple(part.strip() for part in text.split(","))


# Multi-part extensions named in prose (`.model3.json`, `.tar.gz`); dotfiles like `.gitignore` still count as files
FILE_TYPE = re.compile(r"^\.[A-Za-z0-9]+(\.[A-Za-z0-9]+)+$")


class DocsConsistencyTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.files = tracked_files()
        cls.file_set = set(cls.files)
        cls.dirs = {posixpath.dirname(f) for f in cls.files}
        for d in list(cls.dirs):
            while d:
                d = posixpath.dirname(d)
                cls.dirs.add(d)
        cls.basenames = {posixpath.basename(f) for f in cls.files}
        cls.docs = [
            f for f in cls.files if f.endswith(".md") and not f.startswith(EXCLUDED_PREFIXES)
        ]

    def exists(self, path):
        path = path.rstrip("/")
        return path in self.file_set or path in self.dirs

    def test_relative_links_resolve(self):
        broken = []
        for doc in self.docs:
            for target in LINK.findall(read(doc)):
                resolved = posixpath.normpath(posixpath.join(posixpath.dirname(doc), target))
                if not self.exists(resolved):
                    broken.append(f"{doc}: ({target})")
        self.assertEqual([], broken, "links to files that do not exist")

    def test_named_files_exist(self):
        missing = []
        for doc in self.docs:
            for ref in CODE_REF.findall(read(doc)):
                if (doc, ref) in HISTORICAL_MENTIONS:
                    continue
                if FILE_TYPE.match(ref):
                    # A file type such as `.model3.json`, not a file name
                    continue
                rooted = ref.lstrip("./") if ref.startswith(("./", "/")) else ref
                found = (
                    self.exists(rooted)
                    or self.exists(posixpath.normpath(posixpath.join(posixpath.dirname(doc), ref)))
                    or ("/" not in ref and ref in self.basenames)
                    or any(f.endswith("/" + rooted) for f in self.files)
                )
                if not found:
                    missing.append(f"{doc}: `{ref}`")
        self.assertEqual([], missing, "documents name files that do not exist")

    def test_historical_mentions_are_still_needed(self):
        for (doc, ref), reason in HISTORICAL_MENTIONS.items():
            self.assertIn(
                ref, read(doc), f"{doc} no longer mentions {ref}; drop the entry ({reason})"
            )

    def test_phase6_signature_table_matches_code(self):
        declared = set()
        for f in self.files:
            if f.startswith(("app/src/main/kotlin/", "cognitive/src/main/kotlin/")) and f.endswith(".kt"):
                declared.update(signature(s) for s in DECLARED_SIGNATURE.findall(read(f)))
        rows = TABLE_ROW.findall(read(PHASE6_DOC))
        self.assertTrue(rows, f"no tensor-signature table found in {PHASE6_DOC}")
        mismatched = [
            f"{phase}: [{dims}]" for phase, dims in rows if signature(dims) not in declared
        ]
        self.assertEqual(
            [], mismatched, "signatures in the Phase 6 table that the code does not declare"
        )


if __name__ == "__main__":
    unittest.main()
