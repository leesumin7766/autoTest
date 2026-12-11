import base64
import json
import os
import subprocess
import tempfile
import unittest
from datetime import date
from uuid import uuid4
from pathlib import Path
from unittest.mock import patch
from fastapi.testclient import TestClient
import app
import page_worker

EXTRACTION = {'blocks': [{'page': 2, 'blockId': '2:0', 'text': 'Windows 10 Pro 지원', 'bbox': None, 'source': 'PDF_TEXT'}],
              'pageCount': 3, 'emptyPages': [], 'nativePages': [2], 'ocrPages': [], 'imagePages': []}


class ApiTest(unittest.TestCase):
    def setUp(self):
        self.env = patch.dict(os.environ, {'PRODUCT_DESCRIPTION_INTERNAL_TOKEN': 'test-token'})
        self.env.start()
        self.client = TestClient(app.app)
        self.headers = {'X-Internal-Token': 'test-token'}
        self.body = {'pdfBase64': base64.b64encode(b'%PDF-fixture').decode(), 'asOf': '2026-11-02'}
        self.task = f'/tasks/{uuid4()}/1'

    def tearDown(self):
        if hasattr(app, 'runtime'):
            app.runtime.close_all()
        self.env.stop()

    def test_internal_auth_and_invalid_input_never_launch_ocr(self):
        with patch('app.subprocess.run') as process:
            self.assertEqual(403, self.client.post('/analyze', json=self.body).status_code)
            self.assertEqual(422, self.client.post('/analyze', headers=self.headers, json=dict(self.body, pdfBase64='not pdf')).status_code)
            invalid = self.client.post('/analyze', headers=self.headers, json=dict(self.body, asOf='private-document-marker'))
            self.assertEqual(422, invalid.status_code)
            self.assertNotIn('private-document-marker', invalid.text)
            process.assert_not_called()

    def test_another_job_cannot_run_and_failed_ocr_does_not_report_clean(self):
        app.slot.acquire()
        try:
            self.assertEqual(409, self.client.post('/analyze', headers=self.headers, json=self.body).status_code)
        finally:
            app.slot.release()
        with patch('app.subprocess.run', side_effect=OSError('private-document-marker')):
            response = self.client.post('/analyze', headers=self.headers, json=self.body)
            self.assertEqual(503, response.status_code)
            self.assertNotIn('private-document-marker', response.text)

    def test_unreadable_page_means_partial_even_when_qwen_returns_no_candidates(self):
        def extracted(command, **kwargs):
            self.assertEqual(kwargs['stdout'], app.subprocess.DEVNULL)
            Path(command[-1]).write_text(json.dumps({'blocks': [{'page': 1, 'blockId': '1:0', 'text': 'Windows 10 Pro 지원'}], 'pageCount': 2, 'emptyPages': [2]}), encoding='utf-8')
        with patch('app.subprocess.run', side_effect=extracted), patch('app.qwen', return_value=[]):
            response = self.client.post('/analyze', headers=self.headers, json=self.body)
            self.assertEqual(200, response.status_code)
            self.assertEqual('PARTIAL', response.json()['status'])
            self.assertEqual('NEEDS_REVIEW', response.json()['candidates'][0]['status'])
            self.assertTrue(response.json()['warnings'])

    def test_external_model_url_is_rejected_before_network_call(self):
        with patch.dict(os.environ, {'OLLAMA_BASE_URL': 'https://external.invalid'}), patch('app.httpx.Client') as client:
            with self.assertRaises(ValueError):
                app.qwen('문서 데이터')
            client.assert_not_called()

    def test_qwen_uses_schema_and_truncated_output_is_not_accepted(self):
        with patch('app.httpx.Client') as constructor:
            provider = constructor.return_value.__enter__.return_value
            response = provider.post.return_value
            response.json.return_value = {'done_reason': 'stop', 'message': {'content': '{"candidates":[]}'}}
            self.assertEqual([], app.qwen('검사할 원문'))
            self.assertEqual('object', provider.post.call_args.kwargs['json']['format']['type'])
            self.assertFalse(constructor.call_args.kwargs['trust_env'])
            response.json.return_value = {'done_reason': 'length', 'message': {'content': '{"candidates":['}}
            with self.assertRaises(app.ReviewFailure) as error:
                app.qwen('검사할 원문')
            self.assertEqual('LLM_OUTPUT_TRUNCATED', error.exception.code)

    def test_total_page_count_is_returned_before_ocr_and_cancel_fences_late_requests(self):
        with patch('app.pdf_information', return_value=81), patch('app.subprocess.Popen') as process:
            response = self.client.post(self.task + '/prepare', headers=self.headers, json=self.body)
            self.assertEqual(200, response.status_code)
            self.assertEqual(81, response.json()['totalPages'])
            self.assertTrue(response.json()['processorVersion'])
            process.assert_not_called()
            self.assertEqual(403, self.client.post(self.task + '/cancel').status_code)
            cancelled = self.client.post(self.task + '/cancel', headers=self.headers)
            self.assertTrue(cancelled.json()['stopped'])
            late = self.client.post(self.task + '/prepare', headers=self.headers, json=self.body)
            self.assertEqual(409, late.status_code)
            self.assertEqual(409, self.client.post(self.task + '/pages/1', headers=self.headers, json={'asOf': '2026-11-02'}).status_code)
            next_attempt = self.task[:-1] + '2'
            self.assertEqual(200, self.client.post(next_attempt + '/prepare', headers=self.headers, json=self.body).status_code)

    def test_typo_model_defaults_to_the_shared_local_model(self):
        with patch.dict(os.environ, {'MANUAL_REVIEW_QWEN_MODEL': ''}):
            self.assertEqual('gemma4:26b-a4b-it-qat', app.typo_model())
            base = app.processor_version()
        with patch.dict(os.environ, {'MANUAL_REVIEW_QWEN_MODEL': 'qwen3:4b'}):
            self.assertEqual('qwen3:4b', app.typo_model())
            self.assertNotEqual(base, app.processor_version())

    def test_prepare_returns_extractor_version_that_ignores_qwen_model(self):
        with patch('app.pdf_information', return_value=3):
            response = self.client.post(self.task + '/prepare', headers=self.headers, json=self.body)
        self.assertEqual(app.extractor_version(), response.json()['extractorVersion'])
        base = app.extractor_version()
        with patch.dict(os.environ, {'MANUAL_REVIEW_QWEN_MODEL': 'another-qwen-model'}):
            self.assertEqual(base, app.extractor_version())
        with patch.dict(os.environ, {'OCR_FORCE_ALL_PAGES': '1'}):
            self.assertNotEqual(base, app.extractor_version())

    def test_page_result_carries_the_ocr_extraction_it_reviewed(self):
        with tempfile.TemporaryDirectory() as folder:
            target, progress = Path(folder, '2-fixture.json'), Path(folder, 'progress.json')
            def fake_ocr(command, **kwargs):
                Path(command[3]).write_text(json.dumps(EXTRACTION), encoding='utf-8')
                return subprocess.CompletedProcess(command, 0)
            with patch('page_worker.subprocess.run', side_effect=fake_ocr), patch('page_worker.qwen', return_value=[]):
                page_worker.analyze_page('input.pdf', str(target), 2, date(2026, 11, 2), str(progress))
            result = json.loads(target.read_text(encoding='utf-8'))
        self.assertEqual(EXTRACTION, result['extraction'])
        self.assertEqual(2, result['page'])

    def review_body(self, **changes):
        body = {'asOf': '2026-11-02', 'extraction': EXTRACTION}
        body.update(changes)
        return body

    def prepared_task(self):
        with patch('app.pdf_information', return_value=3):
            self.assertEqual(200, self.client.post(self.task + '/prepare', headers=self.headers, json=self.body).status_code)

    def test_review_reviews_supplied_extraction_without_running_ocr(self):
        self.prepared_task()
        def run_in_process(key, command, timeout=21600):
            self.assertEqual(8, len(command))  # Supplied extraction path is the last argument.
            page_worker.analyze_page(command[2], command[3], int(command[4]), date.fromisoformat(command[5]), command[6], command[7])
            return 0
        with patch.object(app.runtime, 'run', side_effect=run_in_process), patch('page_worker.qwen', return_value=[]),                 patch('page_worker.subprocess.run', side_effect=AssertionError('OCR must not run')):
            response = self.client.post(self.task + '/pages/2/review', headers=self.headers, json=self.review_body())
        self.assertEqual(200, response.status_code)
        self.assertEqual(2, response.json()['page'])
        self.assertEqual(EXTRACTION, response.json()['extraction'])
        self.assertEqual('COMPLETED', response.json()['status'])
        folder = app.runtime.session(f'{self.task.split("/")[2]}:1').folder.name
        self.assertEqual([], list(Path(folder).glob('*.extraction.json')))  # Supplied input is removed after the page.

    def test_review_rejects_extraction_that_does_not_match_the_page_or_size_limit(self):
        self.prepared_task()
        wrong_page = dict(EXTRACTION, blocks=[dict(EXTRACTION['blocks'][0], page=1)])
        too_large = dict(EXTRACTION, blocks=[dict(EXTRACTION['blocks'][0], text='가' * 2_000_001)])
        wrong_count = dict(EXTRACTION, pageCount=4)
        with patch.object(app.runtime, 'run') as run:
            for extraction in (wrong_page, too_large, wrong_count):
                response = self.client.post(self.task + '/pages/2/review', headers=self.headers, json=self.review_body(extraction=extraction))
                self.assertEqual(422, response.status_code)
                self.assertEqual({'detail': 'INVALID_REVIEW_INPUT'}, response.json())
            run.assert_not_called()

    def test_review_uses_same_auth_and_state_codes_as_page_endpoint(self):
        self.assertEqual(403, self.client.post(self.task + '/pages/2/review', json=self.review_body()).status_code)
        self.assertEqual(404, self.client.post(self.task + '/pages/2/review', headers=self.headers, json=self.review_body()).status_code)
        self.prepared_task()
        with patch.object(app.runtime, 'run', return_value=1):
            self.assertEqual(503, self.client.post(self.task + '/pages/2/review', headers=self.headers, json=self.review_body()).status_code)
        with patch.object(app.runtime, 'run', side_effect=app.Busy()):
            self.assertEqual(409, self.client.post(self.task + '/pages/2/review', headers=self.headers, json=self.review_body()).status_code)


if __name__ == '__main__':
    unittest.main()
