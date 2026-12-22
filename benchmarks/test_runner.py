"""Exercise the smoke gate with deliberate regressions and incomplete reports."""
import copy
import re
import unittest

import json

from pathlib import Path

from run import (CONSUMER_OPERATIONS, SMALL_ENTRY_OPERATIONS, validate_corpora)
from run import STREAM_OPERATIONS, check_streams, slow_streams, stream_costs
from run import REFERENCE, CHECKSUMS, check_references, JDK_OPERATIONS, REQUIRED_CODECS, compare, merge_rerun, validate

NO_OUTPUT = CHECKSUMS | {"jdk.crc32", "jdk.crc32c", "jdk.adler32"}


def fixture():
    rows = []
    codecs = sorted(REQUIRED_CODECS)
    common = set(CHECKSUMS) | {c + ".decode" for c in codecs} | {c + ".encode.default" for c in codecs}
    for target in ("jvm", "js"):
        for size in (100, 1024, 65536):
            for corpus in ("text", "random", "runs", "stored"):
                operations = common | (JDK_OPERATIONS if target == "jvm" else set())
                if corpus == "stored":
                    operations = {"deflate.decode", "jdk.deflate.decode"} if target == "jvm" else {"deflate.decode"}
                for operation in sorted(operations):
                    rows.append(dict(platform=target, operation=operation, corpus=corpus, bytes=size,
                                     crc32=42, iterations=100, cpu_ns_per_call=[1000.0] * 3,
                                     warmup_calls=20000, warmup_cpu_ns=250_000_000,
                                     output_bytes=None if operation in NO_OUTPUT else size,
                                     allocated_bytes_per_call=None if target == "js" else 64,
                                     mb_per_second=float(size)))
    for entry in json.loads((REFERENCE / "manifest.json").read_text())["files"]:
        if entry["bytes"] == 65536:
            for target in ("jvm", "js"):
                rows.append(dict(rows[0], platform=target, operation=entry["codec"] + ".decode.reference",
                                 corpus=entry["corpus"], bytes=65536, output_bytes=65536,
                                 allocated_bytes_per_call=None if target == "js" else 64, mb_per_second=65536.0))
    runtimes = [dict(platform=target, codecs=codecs) for target in ("jvm", "js")]
    calibration = [dict(platform=target, position=position, cpu_ns_per_call=[1000.0] * 3)
                   for target in ("jvm", "js") for position in ("first", "last")]
    return dict(schema=2, corpus_version=1, profile="smoke", max_slowdown=dict(jvm=1.5, js=1.5),
                max_mean_slowdown=dict(jvm=0.15, js=0.15), per_operation_min_bytes=dict(jvm=0, js=65536),
                runtimes=runtimes, results=rows, calibration=calibration)


def slow_down(row, factor):
    row["cpu_ns_per_call"] = [value * factor for value in row["cpu_ns_per_call"]]
    row["mb_per_second"] = row["bytes"] * 1000 / min(row["cpu_ns_per_call"])


class SmokeGateTest(unittest.TestCase):
    def test_fails_one_operation_over_its_platform_limit(self):
        baseline = fixture()
        current = copy.deepcopy(baseline)
        rows = [row for row in current["results"] if row["platform"] == "jvm" and row["operation"] == "deflate.decode"]
        self.assertGreater(len(rows), 1)
        for row in rows:
            slow_down(row, 2.4)
        compare(current, baseline)
        for row in rows:
            slow_down(row, 2.6 / 2.4)
        with self.assertRaisesRegex(ValueError, "jvm/deflate.decode: .* over"):
            compare(current, baseline)

    def test_one_slow_input_fails_only_above_the_single_input_limit(self):
        baseline = fixture()
        current = copy.deepcopy(baseline)
        # A JIT or cache stall on one input of an operation whose other inputs kept their speed.
        row = next(row for row in current["results"] if row["platform"] == "jvm" and row["operation"] == "deflate.decode")
        slow_down(row, 4.0)
        compare(current, baseline)
        # A slow path that only this input reaches.
        slow_down(row, 10.5 / 4.0)
        with self.assertRaisesRegex(ValueError, "limit 10.00x for a single input"):
            compare(current, baseline)

    def test_fails_a_broad_slowdown_under_the_per_operation_limit(self):
        baseline = fixture()
        current = copy.deepcopy(baseline)
        for row in current["results"]:
            if row["platform"] == "js":
                slow_down(row, 1.17)
        with self.assertRaisesRegex(ValueError, "js geometric mean"):
            compare(current, baseline)

    def test_jvm_checksums_follow_the_jdk_not_the_baseline(self):
        baseline = fixture()
        current = copy.deepcopy(baseline)
        # A CPU with slower CRC instructions: the hand-off and the JDK's reference are both 4x slower.
        for row in current["results"]:
            if row["platform"] == "jvm" and row["operation"] in ("crc32", "jdk.crc32"):
                slow_down(row, 4.0)
        compare(current, baseline)
        # A lost hand-off: crc32 alone is 4x slower than the JDK's in the same run.
        for row in current["results"]:
            if row["platform"] == "jvm" and row["operation"] == "jdk.crc32":
                slow_down(row, 0.25)
        with self.assertRaisesRegex(ValueError, "jdk.crc32 in the same run"):
            compare(current, baseline)

    def test_small_node_inputs_count_only_in_the_mean(self):
        baseline = fixture()
        current = copy.deepcopy(baseline)
        small = next(row for row in current["results"] if row["platform"] == "js" and row["bytes"] == 1024)
        slow_down(small, 50.0)
        compare(current, baseline)
        operation = small["operation"]
        for row in current["results"]:
            if row["platform"] == "js" and row["operation"] == operation and row["bytes"] == 65536:
                slow_down(row, 5.0)
        with self.assertRaisesRegex(ValueError, f"js/{re.escape(operation)}: "):
            compare(current, baseline)

    def test_calibration_cancels_a_slower_machine(self):
        baseline = fixture()
        current = copy.deepcopy(baseline)
        for row in current["results"]:
            slow_down(row, 2.0)
        for row in current["calibration"]:
            row["cpu_ns_per_call"] = [2000.0] * 3
        self.assertAlmostEqual(1.0, compare(current, baseline)["jvm"])

    def test_rerun_keeps_the_faster_time_in_the_first_calibration(self):
        baseline = fixture()
        current = copy.deepcopy(baseline)
        slow_down(current["results"][0], 3.0)
        rerun = copy.deepcopy(current["results"][0])
        # The second run is on a machine twice as slow, but the operation is back to its baseline speed.
        rerun["cpu_ns_per_call"] = [2000.0] * 3
        calibration = [dict(platform="jvm", position=position, cpu_ns_per_call=[2000.0] * 3) for position in ("first", "last")]
        merged = merge_rerun(current, [rerun], calibration)
        self.assertTrue(merged["results"][0]["rerun"])
        self.assertAlmostEqual(1.0, compare(merged, baseline)["jvm"], places=2)

    def test_rejects_missing_node_and_duplicate_rows(self):
        report = fixture()
        report["results"] = [row for row in report["results"] if row["platform"] == "jvm"]
        with self.assertRaisesRegex(ValueError, "No encoder results for .* on js"):
            validate(report)
        report = fixture()
        report["results"].append(report["results"][0])
        with self.assertRaisesRegex(ValueError, "duplicate"):
            validate(report)

    def test_rejects_invalid_cpu_measurements(self):
        for value in (0, -1, float("nan"), float("inf")):
            report = fixture()
            report["results"][0]["mb_per_second"] = value
            with self.assertRaisesRegex(ValueError, "Invalid measurement"):
                validate(report)

    def test_rejects_incomplete_warmup(self):
        for field in ("warmup_calls", "warmup_cpu_ns"):
            report = fixture()
            report["results"][0][field] = 0
            with self.assertRaisesRegex(ValueError, "Invalid measurement"):
                validate(report)

    def test_rejects_corpus_changes_on_either_runtime_or_baseline(self):
        baseline = fixture()
        report = copy.deepcopy(baseline)
        report["results"][0]["crc32"] = 123
        with self.assertRaisesRegex(ValueError, "corpora differ"):
            validate(report)
        for row in report["results"]:
            row["crc32"] = 123
        with self.assertRaisesRegex(ValueError, "Corpus changed"):
            compare(report, baseline)


    def test_rejects_a_codec_without_results_or_missing_from_the_registry(self):
        report = fixture()
        report["results"] = [row for row in report["results"] if not row["operation"].startswith("zstd.encode")]
        with self.assertRaisesRegex(ValueError, "No encoder results for zstd"):
            validate(report)
        report = fixture()
        for meta in report["runtimes"]:
            meta["codecs"] = [c for c in meta["codecs"] if c != "brotli"]
        with self.assertRaisesRegex(ValueError, "missing from the registry"):
            validate(report)

    def test_rejects_a_missing_reference_decode(self):
        report = fixture()
        report["results"] = [row for row in report["results"] if row["operation"] != "zstd.decode.reference"]
        with self.assertRaisesRegex(ValueError, "Incomplete"):
            validate(report)

    def test_a_run_of_some_platforms_compares_with_those_of_the_baseline(self):
        baseline = fixture()
        report = copy.deepcopy(baseline)
        for field in ("results", "calibration", "runtimes"):
            report[field] = [row for row in report[field] if row["platform"] == "jvm"]
        self.assertEqual(["jvm"], list(compare(report, baseline)))
        node_only = copy.deepcopy(baseline)
        for field in ("results", "calibration", "runtimes"):
            node_only[field] = [row for row in node_only[field] if row["platform"] == "js"]
        self.assertEqual(["js"], list(compare(node_only, baseline)))
        with self.assertRaisesRegex(ValueError, "baseline only"):
            compare(baseline, report)

    def test_committed_reference_inputs_match_the_manifest(self):
        check_references()

    def test_rejects_new_or_missing_operations_against_the_baseline(self):
        baseline = fixture()
        report = copy.deepcopy(baseline)
        for row in report["results"]:
            if row["operation"] == "bzip2.encode.default":
                row["operation"] = "bzip2.encode.9"
        with self.assertRaisesRegex(ValueError, "differ from the baseline"):
            compare(report, baseline)


class CorporaSuiteTest(unittest.TestCase):
    def report(self):
        files = [Path("/corpus/alice29.txt"), Path("/corpus/sum")]
        rows = []
        for target in ("jvm", "js"):
            cases = [("file/" + path.name, f"{codec}.{op}") for path in files for codec in ("zstd", "lz4")
                     for op in ("decode", "encode.default")]
            cases += sorted(SMALL_ENTRY_OPERATIONS | CONSUMER_OPERATIONS)
            rows += [dict(platform=target, corpus=corpus, operation=operation, mb_per_second=1.0) for corpus, operation in cases]
        runtimes = [dict(platform=target, codecs=["zstd", "lz4"]) for target in ("jvm", "js")]
        return dict(runtimes=runtimes, results=rows), files

    def test_accepts_a_complete_run_and_rejects_a_missing_file_case(self):
        report, files = self.report()
        validate_corpora(report, files)
        report["results"] = [row for row in report["results"]
                             if not (row["platform"] == "js" and row["corpus"] == "file/sum" and row["operation"] == "lz4.decode")]
        with self.assertRaisesRegex(ValueError, "Incomplete"):
            validate_corpora(report, files)


class StreamsSuiteTest(unittest.TestCase):
    def report(self):
        names = [f"{codec}.{kind}" for codec in sorted(REQUIRED_CODECS)
                 for kind in ("decode.array", "decode.stream", "encode.array", "encode.session")] + sorted(STREAM_OPERATIONS)
        rows = [dict(platform="jvm", operation=name, bytes=1 << 20, output_bytes=1000, cpu_ns_per_call=[2000.0, 1000.0, 3000.0])
                for name in names]
        calibration = [dict(platform="jvm", position=position, cpu_ns_per_call=[500.0]) for position in ("first", "last")]
        return dict(runtimes=[dict(platform="jvm")], results=rows, calibration=calibration)

    def limits(self):
        return dict(max_slowdown=3.0, costs=stream_costs(self.report()))

    def test_accepts_its_own_costs_on_a_slower_machine(self):
        report = self.report()
        for row in report["results"] + report["calibration"]:
            row["cpu_ns_per_call"] = [value * 7 for value in row["cpu_ns_per_call"]]
        check_streams(report, self.limits())

    def test_fails_a_slow_operation(self):
        report = self.report()
        slow_down_stream = next(row for row in report["results"] if row["operation"] == "rar.read")
        slow_down_stream["cpu_ns_per_call"] = [4000.0]
        with self.assertRaisesRegex(ValueError, "rar.read: 4.00x"):
            check_streams(report, self.limits())

    def test_a_second_run_clears_a_stall_and_keeps_a_slowdown(self):
        report = self.report()
        for row in report["results"]:
            if row["operation"] in ("rar.read", "lha.lh5.read"):
                row["cpu_ns_per_call"] = [4000.0]
            row["mb_per_second"] = 1.0
        slow = slow_streams(report, self.limits())
        self.assertEqual({"rar.read", "lha.lh5.read"}, {operation for _, operation, _, _ in slow})
        again = [dict(row, cpu_ns_per_call=[1000.0 if row["operation"] == "rar.read" else 4000.0])
                 for row in report["results"] if row["operation"] in ("rar.read", "lha.lh5.read")]
        merged = merge_rerun(report, again, report["calibration"])
        with self.assertRaisesRegex(ValueError, "^Stream benchmark regression:\njvm/lha.lh5.read: 4.00x[^\n]*$"):
            check_streams(merged, self.limits())

    def test_fails_a_session_that_writes_more_than_the_array_call(self):
        report = self.report()
        next(row for row in report["results"] if row["operation"] == "zstd.encode.session")["output_bytes"] = 1165
        with self.assertRaisesRegex(ValueError, "zstd.encode.session: 1165 bytes"):
            check_streams(report, self.limits())

    def test_rejects_a_missing_operation(self):
        report = self.report()
        report["results"].pop()
        with self.assertRaisesRegex(ValueError, "Incomplete stream results"):
            check_streams(report, self.limits())


if __name__ == "__main__":
    unittest.main()
