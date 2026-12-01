"""Regression tests for pcee Quint CI integration (design: docs/design/pcee-quint-passivation-ci.md).

Uses only the Python standard library (with optional PyYAML if available) and a
fake `quint` executable so tests run deterministically without downloading the
Rust evaluator.
"""

from __future__ import annotations

import json
import os
import re
import shutil
import stat
import subprocess
import tempfile
import unittest
from pathlib import Path

try:
    import yaml  # type: ignore
except ImportError:
    yaml = None

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT_PATH = REPO_ROOT / "tools" / "quint-check-specs.sh"
WORKFLOW_PATH = REPO_ROOT / ".github" / "workflows" / "ci.yml"
PACKAGE_JSON_PATH = REPO_ROOT / "package.json"
EXPECTED_QUINT_VERSION = "0.32.0"


def _find_bash() -> str:
    """Return a bash 4.4+ executable."""
    candidates = []
    which_bash = shutil.which("bash")
    if which_bash:
        candidates.append(which_bash)
    candidates.extend(["/opt/homebrew/bin/bash", "/usr/local/bin/bash", "/bin/bash"])
    for cand in candidates:
        if not cand or not os.access(cand, os.X_OK):
            continue
        proc = subprocess.run(
            [cand, "-c", "printf '%s.%s' \"${BASH_VERSINFO[0]}\" \"${BASH_VERSINFO[1]}\""],
            capture_output=True,
            text=True,
            check=False,
        )
        if proc.returncode == 0 and "." in proc.stdout:
            major, minor = (int(x) for x in proc.stdout.strip().split(".", 1))
            if (major, minor) >= (4, 4):
                return cand
    return "bash"


def _write_executable(path: Path, content: str) -> None:
    path.write_text(content, encoding="utf-8")
    path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


def _make_fake_quint(
    path: Path,
    *,
    version: str = EXPECTED_QUINT_VERSION,
    parse_modules: list[dict] | None = None,
    test_passing_overrides: dict[str, int] | None = None,
    run_behavior: str = "default",
) -> None:
    """Create a fake quint CLI that mimics quint 0.32.0 output."""
    if parse_modules is None:
        parse_modules = [
            # Imported non-test modules (0 runs) that must NOT trigger false failures.
            {"name": "passivationTypes", "declarations": []},
            {"name": "passivation", "declarations": []},
            {"name": "passivationMain", "declarations": []},
            {"name": "passivationB", "declarations": []},
            # Actual test modules declared in *_test.qnt.
            {
                "name": "passivationBTest",
                "declarations": [
                    {"qualifier": "run", "name": "bIdleRecoversTest"},
                    {"qualifier": "run", "name": "bAllWitnessesReachableTest"},
                ],
            },
            {
                "name": "passivationMainTest",
                "declarations": [
                    {"qualifier": "run", "name": "mainWedgesAfterIdleTest"},
                ],
            },
        ]
    overrides_json = json.dumps(test_passing_overrides or {})
    ir_json = json.dumps({"modules": parse_modules})
    script = f"""#!/usr/bin/env python3
import json
import sys

args = sys.argv[1:]
if not args:
    sys.exit(2)

if args[0] == "--version":
    print({version!r})
    sys.exit(0)

cmd = args[0]
if cmd == "typecheck":
    sys.exit(0)

if cmd == "parse":
    out_path = None
    for i, a in enumerate(args):
        if a.startswith("--out="):
            out_path = a.split("=", 1)[1]
        elif a == "--out" and i + 1 < len(args):
            out_path = args[i + 1]
    if not out_path:
        sys.stderr.write("missing --out\\n")
        sys.exit(2)
    with open(out_path, "w", encoding="utf-8") as f:
        f.write({ir_json!r})
    sys.exit(0)

if cmd == "test":
    main_mod = None
    for i, a in enumerate(args):
        if a == "--main" and i + 1 < len(args):
            main_mod = args[i + 1]
        elif a.startswith("--main="):
            main_mod = a.split("=", 1)[1]
    ir = json.loads({ir_json!r})
    overrides = json.loads({overrides_json!r})
    runs = []
    for m in ir["modules"]:
        if m["name"] == main_mod:
            runs = [d["name"] for d in m["declarations"] if d.get("qualifier") == "run"]
    passing = overrides.get(main_mod, len(runs))
    print(f"  {{passing}} passing (10ms)")
    sys.exit(0)

if cmd == "run":
    main_mod = None
    witnesses = []
    in_witnesses = False
    for i, a in enumerate(args):
        if in_witnesses:
            if a.startswith("--"):
                in_witnesses = False
            else:
                witnesses.append(a)
                continue
        if a == "--main" and i + 1 < len(args):
            main_mod = args[i + 1]
        elif a.startswith("--main="):
            main_mod = a.split("=", 1)[1]
        elif a == "--witnesses":
            in_witnesses = True
        elif a.startswith("--witnesses="):
            witnesses.append(a.split("=", 1)[1])

    behavior = {run_behavior!r}
    is_mutant = main_mod in ("passivationMain", "passivationA", "passivationBNoStash", "passivationBStopFirst")

    if behavior == "mutant_no_violation" and is_mutant:
        print("[ok] No violation found (10ms at 1000 traces/second).")
        print("Trace length statistics: max=12, min=8, average=10.00")
        sys.exit(0)

    if behavior == "mutant_no_state_1" and is_mutant:
        print("[State 0]")
        print("[violation] Found an issue (5ms at 200 traces/second).")
        print("error: Invariant violated")
        sys.exit(1)

    if is_mutant:
        print("[State 0]")
        print("[State 1]")
        print("[violation] Found an issue (12ms at 83 traces/second).")
        print("Use --seed=0x7 --backend=rust to reproduce.")
        print("error: Invariant violated")
        sys.exit(1)

    if behavior == "pass_max_1":
        print("[ok] No violation found (10ms at 1000 traces/second).")
        print("Trace length statistics: max=1, min=1, average=1.00")
        for w in witnesses:
            print(f"{{w}} was witnessed in 100 trace(s) out of 100 explored (100.00%)")
        sys.exit(0)

    if behavior == "zero_witness":
        print("[ok] No violation found (10ms at 1000 traces/second).")
        print("Trace length statistics: max=16, min=10, average=12.64")
        for w in witnesses:
            print(f"{{w}} was witnessed in 0 trace(s) out of 100 explored (0.00%)")
        sys.exit(0)

    print("[ok] No violation found (100ms at 10000 traces/second).")
    print("Trace length statistics: max=16, min=10, average=12.64")
    for w in witnesses:
        print(f"{{w}} was witnessed in 100 trace(s) out of 100 explored (100.00%)")
    print("Use --seed=0x7 --backend=rust to reproduce.")
    sys.exit(0)

sys.stderr.write(f"unexpected command: {{cmd}}\\n")
sys.exit(2)
"""
    _write_executable(path, script)


class TestQuintWorkflowAndPackageConfig(unittest.TestCase):
    """Checks repository-level wiring for Quint CI without modifying branch protection."""

    def test_quint_check_script_exists_and_is_executable(self) -> None:
        self.assertTrue(
            SCRIPT_PATH.is_file(),
            f"Expected Quint check script at {SCRIPT_PATH}",
        )
        self.assertTrue(
            os.access(SCRIPT_PATH, os.X_OK),
            f"Expected {SCRIPT_PATH} to be executable",
        )

    def test_package_json_pins_quint_version(self) -> None:
        data = json.loads(PACKAGE_JSON_PATH.read_text(encoding="utf-8"))
        dev_deps = data.get("devDependencies", {})
        self.assertEqual(
            dev_deps.get("@informalsystems/quint"),
            EXPECTED_QUINT_VERSION,
            "package.json must pin @informalsystems/quint to 0.32.0 in devDependencies",
        )
        self.assertIn(
            "aislop",
            dev_deps,
            "Existing aislop devDependency must be preserved",
        )

    def test_ci_workflow_has_quint_job_under_ci_required(self) -> None:
        raw = WORKFLOW_PATH.read_text(encoding="utf-8")
        if yaml is not None:
            doc = yaml.safe_load(raw)
            jobs = doc.get("jobs", {})
            self.assertIn("quint", jobs, ".github/workflows/ci.yml must define jobs.quint")
            quint_job = jobs["quint"]
            self.assertIn("timeout-minutes", quint_job)
            steps_text = json.dumps(quint_job.get("steps", []))
            self.assertIn(
                "tools/quint-check-specs.sh",
                steps_text,
                "jobs.quint must invoke tools/quint-check-specs.sh",
            )

            required_job = jobs.get("required", {})
            self.assertEqual(
                required_job.get("name"),
                "CI required",
                "Existing required check name 'CI required' must remain unchanged",
            )
            needs = required_job.get("needs", [])
            self.assertEqual(
                set(needs),
                {"aislop", "build", "quint"},
                "jobs.required.needs must aggregate aislop, build, and quint",
            )
            req_steps_text = json.dumps(required_job.get("steps", []))
            self.assertIn(
                "needs.quint.result",
                req_steps_text,
                "jobs.required must check needs.quint.result",
            )
        else:
            # Stdlib fallback when PyYAML is not installed.
            self.assertRegex(raw, r"(?m)^  quint:\s*$")
            self.assertIn("tools/quint-check-specs.sh", raw)
            self.assertIn("name: CI required", raw)
            self.assertRegex(raw, r"needs:\s*\[.*quint.*\]")
            self.assertIn("needs.quint.result", raw)


class TestQuintCheckSpecsScript(unittest.TestCase):
    """Contract tests for tools/quint-check-specs.sh using a fake quint binary."""

    def setUp(self) -> None:
        self.tmpdir = Path(tempfile.mkdtemp(prefix="pcee-quint-test-"))
        self.addCleanup(shutil.rmtree, self.tmpdir, True)
        self.specs_dir = self.tmpdir / "specs"
        self.passivation_dir = self.specs_dir / "passivation"
        self.passivation_dir.mkdir(parents=True)
        (self.passivation_dir / "passivation.qnt").write_text("// stub\n", encoding="utf-8")
        (self.passivation_dir / "passivation_test.qnt").write_text("// stub\n", encoding="utf-8")
        self.ci_runs = self.passivation_dir / "ci-runs.txt"
        self.ci_runs.write_text(
            "\n".join(
                [
                    "pass passivation.qnt --main passivationB --invariants noWedge noLostReply singleWriter bookkeeping --max-samples 100 --max-steps 30 --seed 0x7 --witnesses wClientSend wPassivate",
                    "violation passivation.qnt --main passivationMain --invariant noWedge --max-samples 100 --max-steps 20 --seed 0x7",
                ]
            )
            + "\n",
            encoding="utf-8",
        )
        self.lockfile = self.tmpdir / "package-lock.json"
        self.lockfile.write_text(
            json.dumps(
                {
                    "packages": {
                        "node_modules/@informalsystems/quint": {
                            "version": EXPECTED_QUINT_VERSION
                        }
                    }
                }
            ),
            encoding="utf-8",
        )
        self.fake_quint = self.tmpdir / "fake-quint"

    def _run_script(self) -> subprocess.CompletedProcess[str]:
        self.assertTrue(
            SCRIPT_PATH.is_file(),
            f"tools/quint-check-specs.sh does not exist yet at {SCRIPT_PATH}",
        )
        env = os.environ.copy()
        env["QUINT"] = str(self.fake_quint)
        env["QUINT_SPECS_DIR"] = str(self.specs_dir)
        env["QUINT_LOCKFILE"] = str(self.lockfile)
        return subprocess.run(
            [_find_bash(), str(SCRIPT_PATH)],
            cwd=str(self.tmpdir),
            env=env,
            capture_output=True,
            text=True,
            check=False,
        )

    def test_passes_with_imported_non_test_modules_and_valid_runs(self) -> None:
        _make_fake_quint(self.fake_quint)
        proc = self._run_script()
        self.assertEqual(
            proc.returncode,
            0,
            f"Expected pass when IR contains imported non-test modules with 0 runs.\nSTDOUT:\n{proc.stdout}\nSTDERR:\n{proc.stderr}",
        )

    def test_fails_when_mutant_violation_line_finds_no_violation(self) -> None:
        _make_fake_quint(self.fake_quint, run_behavior="mutant_no_violation")
        proc = self._run_script()
        self.assertNotEqual(
            proc.returncode,
            0,
            f"Expected failure when violation line finds no violation.\nSTDOUT:\n{proc.stdout}",
        )

    def test_fails_when_mutant_violation_has_no_state_1(self) -> None:
        _make_fake_quint(self.fake_quint, run_behavior="mutant_no_state_1")
        proc = self._run_script()
        self.assertNotEqual(
            proc.returncode,
            0,
            f"Expected failure when violation counterexample has no [State 1].\nSTDOUT:\n{proc.stdout}",
        )

    def test_fails_when_run_name_does_not_end_in_test(self) -> None:
        _make_fake_quint(
            self.fake_quint,
            parse_modules=[
                {"name": "passivation", "declarations": []},
                {
                    "name": "passivationBTest",
                    "declarations": [
                        {"qualifier": "run", "name": "notEndingInSuffix"},
                    ],
                },
            ],
        )
        proc = self._run_script()
        self.assertNotEqual(
            proc.returncode,
            0,
            f"Expected failure when a run name does not end in Test.\nSTDOUT:\n{proc.stdout}",
        )

    def test_fails_when_pass_line_witness_is_zero(self) -> None:
        _make_fake_quint(self.fake_quint, run_behavior="zero_witness")
        proc = self._run_script()
        self.assertNotEqual(
            proc.returncode,
            0,
            f"Expected failure when a required witness has 0 traces.\nSTDOUT:\n{proc.stdout}",
        )

    def test_fails_when_pass_line_takes_no_step(self) -> None:
        _make_fake_quint(self.fake_quint, run_behavior="pass_max_1")
        proc = self._run_script()
        self.assertNotEqual(
            proc.returncode,
            0,
            f"Expected failure when pass line reports max=1.\nSTDOUT:\n{proc.stdout}",
        )

    def test_fails_when_spec_file_missing_from_ci_runs(self) -> None:
        (self.passivation_dir / "uncovered.qnt").write_text("// stub\n", encoding="utf-8")
        _make_fake_quint(self.fake_quint)
        proc = self._run_script()
        self.assertNotEqual(
            proc.returncode,
            0,
            f"Expected failure when a .qnt spec is missing from ci-runs.txt.\nSTDOUT:\n{proc.stdout}",
        )

    def test_fails_when_qnt_is_misplaced_at_specs_root(self) -> None:
        (self.specs_dir / "stray.qnt").write_text("// stub\n", encoding="utf-8")
        _make_fake_quint(self.fake_quint)
        proc = self._run_script()
        self.assertNotEqual(
            proc.returncode,
            0,
            f"Expected failure when a .qnt file is placed directly under specs/.\nSTDOUT:\n{proc.stdout}",
        )

    def test_fails_when_lockfile_version_mismatches(self) -> None:
        _make_fake_quint(self.fake_quint, version="0.31.0")
        proc = self._run_script()
        self.assertNotEqual(
            proc.returncode,
            0,
            f"Expected failure when quint --version mismatches package-lock.json.\nSTDOUT:\n{proc.stdout}",
        )


if __name__ == "__main__":
    unittest.main()
