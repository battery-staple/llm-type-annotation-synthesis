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
    @@ -9,7 +9,7 @@ class SystemUtilTest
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
        new = sp.apply_file(OLD, entry)
        self.assertIn('"0, 0ns",', new)
        self.assertIn("assertEquals(2, f(2));", new)
        self.assertIn("void added()", new)
        self.assertEqual(len(new.splitlines()), len(OLD.splitlines()) + 6)
        bad = dict(entry, hunks=[(10, entry["hunks"][0][1])])  # misaligned: context does not match
        with self.assertRaises(ValueError):
            sp.apply_file(OLD, bad)

    def test_hunk_counts_keep_dash_lines_as_content(self):
        old = "class T\n{\n    String s = \"\"\"\n-- x\n    \"\"\";\n}\n"
        patch = textwrap.dedent("""\
            diff --git a/T.java b/T.java
            --- a/T.java
            +++ b/T.java
            @@ -3,3 +3,3 @@
                 String s = \"\"\"
            --- x
            +++ y
                 \"\"\";
            \\ No newline at end of file
            """)
        entry = sp.parse_patch(patch)["T.java"]
        self.assertEqual(len(entry["hunks"]), 1)
        self.assertIn("++ y", sp.apply_file(old, entry))

    def test_methods_and_spans(self):
        m = sp.methods(OLD)
        self.assertEqual(set(m), {("SystemUtilTest", n) for n in
                                  ("shouldFormatDuration", "untouched", "bodyChanged", "helper")})
        self.assertTrue(m[("SystemUtilTest", "shouldFormatDuration")][0].startswith("@ParameterizedTest@CsvSource"))
        self.assertIn('"0, 0"', m[("SystemUtilTest", "shouldFormatDuration")][0])  # strings kept
        self.assertNotIn("Javadoc", m[("SystemUtilTest", "bodyChanged")][0])        # comments dropped

    def test_changed_methods(self):
        entry = sp.parse_patch(PATCH)["src/test/java/a/b/SystemUtilTest.java"]
        changed = sp.changed_methods(OLD, sp.apply_file(OLD, entry))
        self.assertEqual(changed, {("SystemUtilTest", n) for n in ("shouldFormatDuration", "bodyChanged", "added")})

    def test_reformatting_and_comments_do_not_count(self):
        new = OLD.replace("assertTrue(true); // a { brace in a comment", "assertTrue( true );   // edited")
        self.assertEqual(sp.changed_methods(OLD, new), set())
        spaced = OLD.replace('"0, 0"', '"0,0"')  # whitespace inside a string literal does count
        self.assertEqual(sp.changed_methods(OLD, spaced), {("SystemUtilTest", "shouldFormatDuration")})

    def test_nested_classes_are_separate(self):
        old = textwrap.dedent("""\
            class Outer
            {
                @Test void same() { assertEquals(1, f()); }

                @Nested
                class Inner
                {
                    @Test void same() { assertEquals(2, g()); }
                }

                @Test void withAnonymous()
                {
                    run(new Runnable() { public void run() { x(); } });
                }
            }
            """)
        new = old.replace("assertEquals(1, f())", "assertEquals(3, f())")
        # the same name in Outer and Outer$Inner: the file-wide declaration count makes it ambiguous,
        # so neither is excused (safe direction)
        self.assertEqual(sp.changed_methods(old, new), set())
        unique = old.replace("@Test void same() { assertEquals(2, g()); }", "@Test void other() { assertEquals(2, g()); }")
        self.assertEqual(sp.changed_methods(unique, unique.replace("assertEquals(1, f())", "assertEquals(3, f())")),
                         {("Outer", "same")})
        self.assertEqual(sp.changed_methods(unique, unique.replace("assertEquals(2, g())", "assertEquals(4, g())")),
                         {("Outer$Inner", "other")})
        self.assertNotIn(("Outer", "run"), sp.methods(old))  # inside a method body
        anon = old.replace("x();", "y();")
        self.assertEqual(sp.changed_methods(old, anon), {("Outer", "withAnonymous")})

    def test_overloads_and_reflowed_headers_are_not_excused(self):
        old = textwrap.dedent("""\
            class T
            {
                @Test void roundTrip() { roundTrip(1); }

                private void roundTrip(int x) { check(x); }

                @Test void a() { f(); } @Test void b() { g(); }
            }
            """)
        changed_helper = old.replace("check(x)", "check(x + 1)")
        self.assertEqual(sp.changed_methods(old, changed_helper), set())
        hidden = textwrap.dedent("""\
            class T
            {
                @Test void a() { } @Test void roundTrip() { roundTrip(1); }

                private void roundTrip(int x) { check(x); }
            }
            """)
        self.assertEqual(sp.changed_methods(hidden, hidden.replace("check(x)", "check(x + 1)")), set())
        self.assertEqual(sp._declaration_count(sp._scan(hidden, False), "roundTrip"), 2)
        reflowed = old.replace("{ f(); } @Test void b()", "{ f(); }\n    @Test void b()")
        self.assertEqual(sp.changed_methods(old, reflowed), set())

    def test_method_added_above_another_does_not_touch_it(self):
        new = OLD.replace("    @Test void untouched()", "    @Test void inserted() { }\n\n    @Test void untouched()")
        self.assertEqual(sp.changed_methods(OLD, new), {("SystemUtilTest", "inserted")})

    def test_annotated_field_is_not_part_of_the_next_method(self):
        old = textwrap.dedent("""\
            class T
            {
                @SuppressWarnings("x") static final List<String> L = List.of(
                    "a",
                    "b");
                @Test void t() { check(L); }
            }
            """)
        self.assertEqual(sp.changed_methods(old, old.replace('"b"', '"c"')), set())

    def test_touched_tests(self):
        touched = sp.touched_tests([PATCH], lambda path: OLD if path.endswith("SystemUtilTest.java") else None)
        self.assertEqual(touched, {("a.b.SystemUtilTest", n) for n in ("shouldFormatDuration", "bodyChanged", "added")}
                         | {("a.b.NewTest", "fresh")})

    def test_judge(self):
        touched = {("a.b.SystemUtilTest", "shouldFormatDuration"), ("a.b.SystemUtilTest", "bodyChanged")}
        fail = lambda c, m: {"test_class": c, "test_method": m, "failure_message": "boom"}
        ok = sp.judge([fail("a.b.SystemUtilTest", "shouldFormatDuration(long, String)[1]"),
                       fail("a.b.SystemUtilTest", "bodyChanged()")], touched)
        self.assertTrue(ok["qualifies"])
        self.assertEqual(ok["excused"][0]["failure"], "boom")
        bad = sp.judge([fail("a.b.SystemUtilTest", "shouldFormatDuration(long, String)[1]"),
                        fail("a.b.SystemUtilTest", "untouched()")], touched)
        self.assertFalse(bad["qualifies"])
        self.assertEqual([e["test"] for e in bad["not_excused"]], ["a.b.SystemUtilTest#untouched()"])
        self.assertFalse(sp.judge([], touched)["qualifies"])
        self.assertFalse(sp.judge([fail("a.b.SystemUtilTest$Inner", "bodyChanged()")], touched)["qualifies"])
        self.assertFalse(sp.judge([fail("a.b.SystemUtilTest", "[1] 0, 0ns")], touched)["qualifies"])
        self.assertFalse(sp.judge([fail("a.b.SystemUtilTest", "bodyChanged handles x")], touched)["qualifies"])
        self.assertFalse(sp.judge([fail("a.b.RegTest", "regression()")], touched)["qualifies"])  # T_reg: same rule

    def test_names(self):
        self.assertEqual(sp.class_of_path("core/src/test/java/a/b/C.java"), "a.b.C")
        self.assertIsNone(sp.class_of_path("src/test/resources/x.txt"))
        self.assertEqual(sp.package_of("source/cms/T.java", "// c\npackage cms.www;\nclass T {}"), "cms.www")
        self.assertEqual(sp.package_of("core/src/test/java/a/b/C.java", ""), "a.b")
        self.assertEqual(sp.method_name_of("shouldX(long, String)[2]"), "shouldX")
        self.assertEqual(sp.method_name_of("shouldX"), "shouldX")
        self.assertIsNone(sp.method_name_of("[1] a"))
        self.assertIsNone(sp.method_name_of("shouldX handles empty input"))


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
                CREATE TABLE test_runs (test_run_id TEXT, run_id TEXT, stage TEXT, suite_kind TEXT,
                                        attempt_number INTEGER, created_at TEXT);
                CREATE TABLE test_executions (test_run_id TEXT, test_class TEXT, test_method TEXT, status TEXT,
                                              failure_message TEXT, is_regression_test INTEGER DEFAULT 0);
                INSERT INTO evaluation_runs VALUES ('r1','x-b1','B','success','1'), ('r2','x-b1','B','success','2'),
                                                   ('r3','x-b1','B','success','3');
                INSERT INTO v_evaluation_verdicts VALUES ('r1','suite_failure',1), ('r2','suite_failure',1),
                                                         ('r3','suite_failure',0);
                INSERT INTO step_trajectories VALUES ('r1','triage',1,1,'key1'), ('r2','triage',1,1,'key1'),
                                                     ('r3','triage',1,1,'key1');
                INSERT INTO test_runs VALUES ('t0','r1','verification','pre_existing_suite',1,'2'),
                                             ('t1','r1','verification','pre_existing_suite',2,'1'),
                                             ('t2','r2','verification','pre_existing_suite',1,'1');
                INSERT INTO test_executions VALUES ('t1','a.b.SystemUtilTest','shouldFormatDuration(long, String)[1]','FAILED','e',0),
                                                   ('t1','a.b.SystemUtilTest','untouched()','PASSED',NULL,0),
                                                   ('t1','a.b.Other','reg()','FAILED','flagged T_reg row',1),
                                                   ('t0','a.b.SystemUtilTest','untouched()','FAILED','older attempt',0),
                                                   ('t2','a.b.SystemUtilTest','untouched()','FAILED','x',0);
            """)
            c.commit()
            c.close()
            out = tmp / "out.json"
            sp.main(["--db", str(db), "--batch", "B", "--benchmarks", str(tmp / "benchmarks.yaml"),
                     "--idmap", str(tmp / "idmap.json"), "--cache", str(tmp / "cache"), "--out", str(out)])
            res = json.loads(out.read_text())
            self.assertEqual(res[sp.KEY], ["r1"])
            self.assertEqual(set(res["details"]), {"r1", "r2"})  # r3: T_reg failed, not considered
            self.assertEqual([e["test"] for e in res["details"]["r2"]["not_excused"]], ["a.b.SystemUtilTest#untouched()"])
            self.assertEqual(res["batch"], "B")


if __name__ == "__main__":
    unittest.main()
