import unittest

from sbom import runtime


class RuntimeGraph(unittest.TestCase):
    def test_resolved_versions_edges_and_constraints(self):
        report = r'''debugRuntimeClasspath - Resolved configuration for runtime for variant: debug
+--- group:name:1
|    +--- org:dep:1 -> 2.0
|    \--- org:constraint:1 (c)
\--- org:dep:2.0 (*)

BUILD SUCCESSFUL in 2s'''
        graph = runtime(report)
        self.assertEqual({'group:name:1', 'org:dep:2.0'}, graph['tv'])
        self.assertEqual({'org:dep:2.0'}, graph['group:name:1'])
        self.assertNotIn('org:constraint:1', graph)

    def test_rejects_incomplete_or_unresolved_reports(self):
        for report in ('', 'debugRuntimeClasspath - test\n+--- a:b:1 FAILED\nBUILD SUCCESSFUL',
                       'debugRuntimeClasspath - test\n+--- a:b:1', 'releaseRuntimeClasspath - test\n+--- a:b:1\nBUILD SUCCESSFUL',
                       'debugRuntimeClasspath - test\n+--- a:b:1\n|    |    +--- a:b:2\nBUILD SUCCESSFUL'):
            with self.subTest(report=report), self.assertRaises(ValueError):
                runtime(report)
