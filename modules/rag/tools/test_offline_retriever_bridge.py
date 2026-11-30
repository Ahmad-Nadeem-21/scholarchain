#!/usr/bin/env python3
"""Tests of the Python bridge with a stub child process (no JVM, no AWS, no model).
Run: python -m unittest discover -s modules/rag/tools -v
"""
import contextlib
import io
import json
import os
import sys
import tempfile
import textwrap
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import offline_retriever_bridge as B  # noqa: E402

STUB = textwrap.dedent('''
    import json, sys
    for line in sys.stdin:
        req = json.loads(line)
        op = req["op"]
        if op == "meta":
            out = {"ok": True, "meta": {"name": "stub", "version": "1", "cloud": False, "anchors_used": True, "indexes": ["i"], "embedding": None}}
        elif op == "retrieve" and req["mode"] == "explode":
            out = {"ok": False, "error": "boom"}
        elif op == "retrieve" and req["mode"] == "die":
            sys.exit(7)
        elif op == "retrieve":
            out = {"ok": True, "result": {"ranked": [{"key": "k1", "score": 1.0, "score_kind": "s"}], "embedding": None,
                   "aws_calls": {"embedding": 0, "query_vectors": 0}, "abstained": False, "notes": {"echo": req["query"]["query_id"], "k": req["k"]}}}
        elif op == "stats":
            out = {"ok": True, "stats": {"n": 1}}
        elif op == "quit":
            print(json.dumps({"ok": True, "bye": True}), flush=True)
            break
        else:
            out = {"ok": False, "error": "unknown"}
        print(json.dumps(out), flush=True)
''')


class BridgeTests(unittest.TestCase):
    def setUp(self):
        self.d = tempfile.mkdtemp()
        self.stub = os.path.join(self.d, "stub.py")
        with open(self.stub, "w", encoding="utf-8") as f:
            f.write(STUB)
        self.r = B.ScalaRetriever([sys.executable, self.stub])

    def tearDown(self):
        self.r.close()

    def test_meta_and_retrieve_follow_the_runner_protocol(self):
        m = self.r.meta()
        self.assertEqual(m["name"], "stub")
        self.assertTrue(m["anchors_used"])
        out = self.r.retrieve({"query_id": "q1", "text": "t"}, "graph-only", 7)
        self.assertEqual(out["ranked"][0]["key"], "k1")
        self.assertEqual(out["aws_calls"], {"embedding": 0, "query_vectors": 0})
        self.assertFalse(out["abstained"])
        self.assertEqual(out["notes"], {"echo": "q1", "k": 7})
        self.assertEqual(self.r.stats(), {"n": 1})

    def test_an_error_response_raises_and_the_session_goes_on(self):
        with self.assertRaises(RuntimeError) as cm:
            self.r.retrieve({"query_id": "q"}, "explode", 1)
        self.assertIn("boom", str(cm.exception))
        self.assertEqual(self.r.retrieve({"query_id": "q2"}, "rank-fusion", 1)["ranked"][0]["key"], "k1")

    def test_a_dead_child_raises_instead_of_hanging(self):
        with self.assertRaises(RuntimeError):
            self.r.retrieve({"query_id": "q"}, "die", 1)
        with self.assertRaises(RuntimeError):
            self.r.meta()

    def test_command_comes_from_the_environment_and_no_aws_is_explicit(self):
        cp = os.path.join(self.d, "cp.txt")
        with open(cp, "w", encoding="utf-8") as f:
            f.write("a.jar;b.jar\n")
        env = {"SCHOLARCHAIN_E_RAG_CLASSPATH_FILE": cp, "SCHOLARCHAIN_E_GRAPH_RUN_DIR": "g", "SCHOLARCHAIN_E_KEY_INDEX": "k",
               "SCHOLARCHAIN_E_VECTOR_RUN_ID": "run:v1:x", "SCHOLARCHAIN_E_JAVA_OPTS": "-Xmx2g"}
        cmd = B.build_command(env)
        self.assertEqual(cmd[:4], ["java", "-Xmx2g", "-Dlogback.configurationFile=" + B.LOGBACK_STDERR, "-cp"])
        self.assertTrue(os.path.isfile(B.LOGBACK_STDERR))
        own = B.build_command(dict(env, SCHOLARCHAIN_E_JAVA_OPTS="-Dlogback.configurationFile=/x/own.xml"))
        self.assertEqual([c for c in own if c.startswith("-Dlogback")], ["-Dlogback.configurationFile=/x/own.xml"])
        self.assertIn("--serve", cmd)
        self.assertEqual(cmd[cmd.index("--vector-run-id") + 1], "run:v1:x")
        self.assertNotIn("--no-aws", cmd)
        env2 = dict(env, SCHOLARCHAIN_E_RAG_NO_AWS="1")
        del env2["SCHOLARCHAIN_E_VECTOR_RUN_ID"]
        cmd2 = B.build_command(env2)
        self.assertIn("--no-aws", cmd2)
        # the main class: services main by default, rag-only main for --no-aws, an explicit value wins
        self.assertEqual(cmd[cmd.index("-cp") + 2], B.SERVICES_MAIN)
        self.assertEqual(cmd2[cmd2.index("-cp") + 2], B.RAG_ONLY_MAIN)
        cmd3 = B.build_command(dict(env, SCHOLARCHAIN_E_RAG_MAIN="x.y.Main"))
        self.assertEqual(cmd3[cmd3.index("-cp") + 2], "x.y.Main")
        self.assertNotIn("--vector-run-id", cmd2)
        # without --no-aws the vector run is required
        with self.assertRaises(RuntimeError):
            B.build_command({k: v for k, v in env.items() if k != "SCHOLARCHAIN_E_VECTOR_RUN_ID"})
        with self.assertRaises(RuntimeError):
            B.build_command({})


NOISY = textwrap.dedent('''
    import json, sys
    mode = sys.argv[1]
    for line in sys.stdin:
        req = json.loads(line)
        if req["op"] == "quit":
            break
        if mode == "log-then-json":
            print("01:42:28 WARN something from a library", flush=True)
            print("19:13:06.254 [main] DEBUG org.apache.parquet.hadoop.ParquetFileReader -- File length 1", flush=True)
            print("{", flush=True)
            print(json.dumps({"ok": True, "meta": {"name": "noisy"}}), flush=True)
        elif mode == "malformed":
            print('{"ok":true,"meta":', flush=True)
        elif mode == "array":
            print("[1]", flush=True)
            print('{"ok"', flush=True)
        elif mode == "flood":
            for i in range(5000):
                print("noise %d" % i, flush=True)
''')


class NoisyStdoutTests(unittest.TestCase):
    def start(self, mode):
        d = tempfile.mkdtemp()
        path = os.path.join(d, "noisy.py")
        with open(path, "w", encoding="utf-8") as f:
            f.write(NOISY)
        return B.ScalaRetriever([sys.executable, path, mode])

    def test_timestamped_log_lines_are_skipped_counted_and_echoed_to_stderr(self):
        r = self.start("log-then-json")
        err = io.StringIO()
        try:
            with contextlib.redirect_stderr(err):
                self.assertEqual(r.meta(), {"name": "noisy"})
            self.assertEqual(r.skipped_lines, 3)
            self.assertIn("01:42:28 WARN something from a library", err.getvalue())
            self.assertIn("skipped non-protocol", err.getvalue())
        finally:
            r.close()

    def test_a_malformed_protocol_line_names_the_source_the_line_and_the_traceback(self):
        r = self.start("malformed")
        try:
            with self.assertRaises(RuntimeError) as cm:
                r.meta()
            msg = str(cm.exception)
            self.assertIn("retriever stdout", msg)
            self.assertIn("malformed protocol line", msg)
            self.assertIn('{"ok":true,"meta":', msg)
            self.assertIn("JSONDecodeError", msg)
            self.assertIn("Traceback", msg)
        finally:
            r.close()

    def test_a_non_object_protocol_line_is_refused(self):
        r = self.start("array")
        try:
            with self.assertRaises(RuntimeError) as cm:
                r.meta()
            self.assertIn("retriever stdout", str(cm.exception))
        finally:
            r.close()

    def test_a_flood_of_non_protocol_output_is_bounded(self):
        r = self.start("flood")
        try:
            with contextlib.redirect_stderr(io.StringIO()):
                with self.assertRaises(RuntimeError) as cm:
                    r.meta()
            self.assertIn("non-protocol lines", str(cm.exception))
        finally:
            r.close()

    def test_the_old_failure_text_is_gone(self):
        # the symptom was a bare json "Extra data: line 1 column 3 (char 2)" from a timestamped log line
        with self.assertRaises(json.JSONDecodeError) as cm:
            json.loads("01:42:28 WARN x")
        self.assertIn("Extra data", str(cm.exception))
        r = self.start("log-then-json")
        try:
            with contextlib.redirect_stderr(io.StringIO()):
                r.meta()
        finally:
            r.close()


if __name__ == "__main__":
    unittest.main()
