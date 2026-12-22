"""Regression tests for the local E2E runner."""
import tempfile
import unittest
from unittest.mock import Mock, patch

import run


class ReplayTests(unittest.TestCase):
    clip = [{'type': 4, 'timestamp': 1}, {'type': 2, 'timestamp': 1}, {'type': 3, 'timestamp': 2}]
    stream = [{'type': 4, 'timestamp': 2}, {'type': 2, 'timestamp': 2}, {'type': 3, 'timestamp': 3}]

    def test_stream_starts_at_the_boundary_of_the_exact_issue_clip(self):
        merged = self.clip + self.stream
        self.assertEqual(self.stream, run.streamed_events(merged, self.clip))
        # A session with multiple snapshots can still be missing its issue clip.
        later = [{'type': 4, 'timestamp': 3}, {'type': 2, 'timestamp': 3}]
        self.assertEqual([], run.streamed_events(self.stream + later, self.clip))
        other = self.clip[:-1] + [dict(self.clip[-1], data={'source': 2})]
        self.assertEqual([], run.streamed_events(merged, other))
        self.assertEqual([], run.streamed_events(merged, self.clip[:-1]))

    def test_resize_duplicate_or_incomplete_upload_is_not_a_later_recording(self):
        resized = self.clip + self.stream[:2]
        self.assertEqual([], run.streamed_events(resized, resized))
        self.assertEqual([], run.streamed_events(self.clip * 2, self.clip))
        self.assertEqual([], run.streamed_events(self.clip + self.stream[1:], self.clip))
        self.assertFalse(run.is_rrweb([self.clip[0], self.clip[2], self.clip[1]]))


class SnapshotTests(unittest.TestCase):
    def test_span_search_is_scoped_before_pagination(self):
        identity = {'key': 'service.instance.id', 'value': 'mine'}
        span = {'scopeName': 'traceway-android', 'spanId': 'one'}

        def rows(path, since, extra=None, size=500):
            if path == '/api/logs':
                return []
            if path == '/api/sessions':
                self.assertEqual(extra['attributeFilters'], [identity])
                return [{'id': 'session', 'attributes': {'service.instance.id': 'mine'}}]
            self.assertEqual(path, '/api/spans/search')
            self.assertEqual(extra['attributeFilters'], [{'key': 'session.id', 'value': 'session'}])
            return [span]  # The API omits attributes from search rows.

        api = Mock(all_pages=rows)
        api.page.return_value = ([span, dict(span, spanId='other')], {})
        snapshot = run.Snapshot(api, None, 'mine', 'http://localhost:9000')
        self.assertEqual(snapshot.spans, [span])


class ConfigCleanupTests(unittest.TestCase):
    def test_startup_failure_leaves_existing_rules_alone(self):
        project = {'id': 'p', 'name': 'Test', 'framework': 'android', 'token': 'token'}
        existing = {'id': 42, 'name': 'e2e android existing project rule'}
        replies = {
            '/api/login': {'token': 'session', 'projects': [project]},
            '/api/projects': [project],
            '/api/sdk-config/rules': {'data': [existing]},
        }
        calls = []

        def call(method, path, *args, **kwargs):
            calls.append((method, path))
            return 200, replies.get(path)

        with tempfile.TemporaryDirectory() as out:
            args = ['run.py', '--base', 'http://localhost', '--email', 'test', '--password', 'pass',
                    '--project', 'Test', '--out', out]
            with patch.object(run.Api, 'call', side_effect=call), patch('sys.argv', args), \
                    patch.object(run, 'Tee', side_effect=lambda path: run.sys.stdout), \
                    patch.object(run, 'build', side_effect=OSError('aborted')), self.assertRaisesRegex(OSError, 'aborted'):
                run.main()
        self.assertFalse([path for method, path in calls if method == 'DELETE'])

    def test_cleanup_removes_only_successful_creations_still_outstanding(self):
        api = run.Api.__new__(run.Api)
        api.pending_deletes = set()
        api.call = Mock(side_effect=[(201, {'id': 1}), (201, {'id': 2}), (409, {'id': 42}),
                                     (204, None), (200, None)])
        api.create_config('rules', {})
        api.create_config('captures', {})
        api.create_config('rules', {})
        with self.assertRaises(ValueError):
            api.remove_config('/api/sdk-config/rules/42')
        api.remove_config('/api/sdk-config/captures/2')
        check = Mock()
        api.cleanup(check)
        api.cleanup(check)
        check.assert_called_once_with(True, 'cleaned up /api/sdk-config/rules/1', '200')
        self.assertEqual(api.pending_deletes, set())


if __name__ == '__main__':
    unittest.main()
