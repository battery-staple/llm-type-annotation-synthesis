import json
import sqlite3
import subprocess
import tempfile
import textwrap
import unittest
from pathlib import Path

from analysis import negative_examples_suite_patch_tests as sp

OLD = textwrap.dedent("""\
    package a.b;

    import org.junit.jupiter.api.Test;

    class SystemUtilTest
    {
        private static final int LIMIT = 3;

        @ParameterizedTest
        @CsvSource({
            "0, 0",
            "999, 999"
        })
        void shouldFormatDuration(final long value, final String expected)
        {
            assertEquals(expected, SystemUtil.formatDuration(value));
        }

        @Test void untouched()
        {
            assertTrue(true); // a { brace in a comment
            String s = "} not a brace";
        }

        /**
         * Javadoc.
         */
        @Test
        public void bodyChanged() throws Exception
        {
            assertEquals(1, f(1));
        }

        private int helper()
        {
            return LIMIT;
        }
    }
    """)

PATCH = textwrap.dedent("""\
    diff --git a/src/test/java/a/b/SystemUtilTest.java b/src/test/java/a/b/SystemUtilTest.java
    index 1111111..2222222 100644
    --- a/src/test/java/a/b/SystemUtilTest.java
    +++ b/src/test/java/a/b/SystemUtilTest.java
    @@ -9,8 +9,8 @@ class SystemUtilTest
         @ParameterizedTest
         @CsvSource({
    -        "0, 0",
    -        "999, 999"
    +        "0, 0ns",
    +        "999, 999ns"
         })
         void shouldFormatDuration(final long value, final String expected)
         {
    @@ -29,6 +29,7 @@ class SystemUtilTest
         public void bodyChanged() throws Exception
         {
             assertEquals(1, f(1));
    +        assertEquals(2, f(2));
         }

         private int helper()
    @@ -36,3 +37,8 @@ class SystemUtilTest
             return LIMIT;
         }
    +
    +    @Test void added()
    +    {
    +        assertTrue(f(0) == 0);
    +    }
     }
    diff --git a/src/test/java/a/b/NewTest.java b/src/test/java/a/b/NewTest.java
    new file mode 100644
    index 0000000..3333333
    --- /dev/null
    +++ b/src/test/java/a/b/NewTest.java
    @@ -0,0 +1,5 @@
    +package a.b;
    +class NewTest
    +{
    +    @Test void fresh() { }
    +}
    """)


class PatchTest(unittest.TestCase):
    def test_apply_reproduces_new_file(self):
        entry = sp.parse_patch(PATCH)["src/test/java/a/b/SystemUtilTest.java"]
        new, changed_old, changed_new, inserted = sp.apply_file(OLD, entry)
        self.assertIn('"0, 0ns",', new)
        self.assertIn("assertEquals(2, f(2));", new)
        self.assertIn("void added()", new)
        self.assertEqual(len(new.splitlines()), len(OLD.splitlines()) + 6)
        self.assertEqual({11, 12}, changed_old)
        self.assertEqual({13, 32, 38}, inserted)  # 13: the replacement rows
        bad = dict(entry, hunks=[(10, entry["hunks"][0][1])])  # misaligned: context does not match
        with self.assertRaises(ValueError):
            sp.apply_file(OLD, bad)

    def test_method_spans_include_annotations_and_skip_literal_braces(self):
        spans = {n: (a, b) for n, a, b in sp.method_spans(OLD)}
        self.assertEqual(spans["shouldFormatDuration"][0], 9)   # from @ParameterizedTest
        self.assertEqual(spans["untouched"], (19, 23))          # comment/string braces ignored
        self.assertEqual(spans["bodyChanged"][0], 28)           # Javadoc not included, @Test is
        self.assertIn("helper", spans)

    def test_method_added_above_another_does_not_touch_it(self):
        patch = textwrap.dedent("""\
            diff --git a/src/test/java/a/b/SystemUtilTest.java b/src/test/java/a/b/SystemUtilTest.java
            --- a/src/test/java/a/b/SystemUtilTest.java
            +++ b/src/test/java/a/b/SystemUtilTest.java
            @@ -18,3 +18,6 @@ class SystemUtilTest
             
            +    @Test void inserted() { }
            +
                 @Test void untouched()
                 {
            """)
        touched = sp.touched_by_class([patch], lambda path: OLD)
        self.assertEqual(touched["a.b.SystemUtilTest"], {"inserted"})

    def test_touched_methods(self):
        touched = sp.touched_by_class([PATCH], lambda path: OLD if path.endswith("SystemUtilTest.java") else None)
        self.assertEqual(touched["a.b.SystemUtilTest"], {"shouldFormatDuration", "bodyChanged", "added"})
        self.assertEqual(touched["a.b.NewTest"], {"fresh"})

    def test_judge(self):
        touched = {"a.b.SystemUtilTest": {"shouldFormatDuration", "bodyChanged"}}
        fail = lambda c, m: {"test_class": c, "test_method": m}
        ok = sp.judge([fail("a.b.SystemUtilTest", "shouldFormatDuration(long, String)[1]"),
                       fail("a.b.RegTest", "regression()")], touched, "a.b.RegTest", "regression")
        self.assertTrue(ok["qualifies"])
        bad = sp.judge([fail("a.b.SystemUtilTest", "shouldFormatDuration(long, String)[1]"),
                        fail("a.b.SystemUtilTest", "untouched()")], touched, "a.b.RegTest", "regression")
        self.assertFalse(bad["qualifies"])
        self.assertEqual(bad["not_excused"], ["a.b.SystemUtilTest#untouched()"])
        self.assertFalse(sp.judge([], touched, "a.b.RegTest", "regression")["qualifies"])
        nested = sp.judge([fail("a.b.SystemUtilTest$Inner", "bodyChanged()")], touched, "x.Y", "z")
        self.assertTrue(nested["qualifies"])
        display = sp.judge([fail("a.b.SystemUtilTest", "[1] 0, 0ns")], touched, "x.Y", "z")
        self.assertFalse(display["qualifies"])  # a display name that is not a method name is not excused

    def test_class_and_method_names(self):
        self.assertEqual(sp.class_of_path("core/src/test/java/a/b/C.java"), "a.b.C")
        self.assertIsNone(sp.class_of_path("src/test/resources/x.txt"))
        self.assertEqual(sp.class_of_source("source/cms/T.java", "// c\npackage cms.www;\nclass T {}"), "cms.www.T")
        self.assertEqual(sp.class_of_source("core/src/test/java/a/b/C.java", ""), "a.b.C")
        self.assertEqual(sp.method_name_of("shouldX(long, String)[2]"), "shouldX")
        self.assertIsNone(sp.method_name_of("[1] a"))


class EndToEndTest(unittest.TestCase):
    def test_main(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            repo = tmp / "repo"
            (repo / "src/test/java/a/b").mkdir(parents=True)
            (repo / "src/test/java/a/b/SystemUtilTest.java").write_text(OLD)
            run = lambda *c: subprocess.run(["git", "-C", str(repo), *c], check=True, capture_output=True, text=True)
            run("init", "-q")
            run("-c", "user.email=t@t", "-c", "user.name=t", "add", ".")
            run("-c", "user.email=t@t", "-c", "user.name=t", "commit", "-qm", "c")
            parent = run("rev-parse", "HEAD").stdout.strip()
            bundle = tmp / "cache/triage/key1"
            bundle.mkdir(parents=True)
            (bundle / "test_patch.diff").write_text(PATCH)
            (tmp / "benchmarks.yaml").write_text(textwrap.dedent(f"""\
                benchmarks:
                  - id: "x-fmt"
                    repo_url: "{repo}"
                    parent_hash: "{parent}"
                    regression_test_class: "a.b.SystemUtilTest"
                    regression_test_method: "shouldFormatDuration"
                families:
                  - id: "fam"
                """))
            (tmp / "idmap.json").write_text(json.dumps({"x-b1": {"id": "x-fmt"}}))
            db = tmp / "p.db"
            c = sqlite3.connect(db)
            c.executescript("""
                CREATE TABLE evaluation_runs (run_id TEXT, benchmark_id TEXT, batch_id TEXT, status TEXT, started_at TEXT);
                CREATE TABLE v_evaluation_verdicts (run_id TEXT, verdict TEXT, reg_test_passed INTEGER);
                CREATE TABLE step_trajectories (run_id TEXT, step_name TEXT, success INTEGER, step_number INTEGER, cas_key TEXT);
                CREATE TABLE test_runs (test_run_id TEXT, run_id TEXT, stage TEXT, suite_kind TEXT, created_at TEXT);
                CREATE TABLE test_executions (test_run_id TEXT, test_class TEXT, test_method TEXT, status TEXT);
                INSERT INTO evaluation_runs VALUES ('r1','x-b1','B','success','1'), ('r2','x-b1','B','success','2'),
                                                   ('r3','x-b1','B','success','3');
                INSERT INTO v_evaluation_verdicts VALUES ('r1','suite_failure',1), ('r2','suite_failure',1),
                                                         ('r3','suite_failure',0);
                INSERT INTO step_trajectories VALUES ('r1','triage',1,1,'key1'), ('r2','triage',1,1,'key1'),
                                                     ('r3','triage',1,1,'key1');
                INSERT INTO test_runs VALUES ('t1','r1','verification','pre_existing_suite','1'),
                                             ('t2','r2','verification','pre_existing_suite','1');
                INSERT INTO test_executions VALUES ('t1','a.b.SystemUtilTest','shouldFormatDuration(long, String)[1]','FAILED'),
                                                   ('t1','a.b.SystemUtilTest','untouched()','PASSED'),
                                                   ('t2','a.b.SystemUtilTest','untouched()','FAILED');
            """)
            c.commit()
            c.close()
            out = tmp / "out.json"
            sp.main(["--db", str(db), "--batch", "B", "--benchmarks", str(tmp / "benchmarks.yaml"),
                     "--idmap", str(tmp / "idmap.json"), "--cache", str(tmp / "cache"), "--out", str(out)])
            res = json.loads(out.read_text())
            self.assertEqual(res[sp.KEY], ["r1"])
            self.assertEqual(set(res["details"]), {"r1", "r2"})  # r3: T_reg failed, not considered
            self.assertEqual(res["details"]["r2"]["not_excused"], ["a.b.SystemUtilTest#untouched()"])


if __name__ == "__main__":
    unittest.main()
