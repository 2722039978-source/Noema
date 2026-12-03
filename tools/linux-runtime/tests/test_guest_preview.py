import importlib.util
import io
import pathlib
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer


path = pathlib.Path(__file__).resolve().parents[1] / "guest" / "noema-preview.py"
spec = importlib.util.spec_from_file_location("guest_preview", path)
preview = importlib.util.module_from_spec(spec)
spec.loader.exec_module(preview)


class Fixture(BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(302 if self.path == "/redirect" else 200)
        self.send_header("Content-Type", "text/plain")
        self.send_header("Set-Cookie", "not-forwarded=1")
        self.end_headers()
        self.wfile.write(b"hello")

    def log_message(self, *args):
        pass


class GuestPreviewTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.server = HTTPServer(("127.0.0.1", 0), Fixture)
        cls.port = cls.server.server_address[1]
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        cls.thread.join()

    def test_port_probe_and_single_public_response(self):
        out = io.BytesIO()
        preview.main("probe", self.port, io.BytesIO(), out)
        self.assertEqual(out.getvalue(), b"NOEMA_HTTP_PREVIEW_1\n")
        out = io.BytesIO()
        preview.main("read", self.port, io.BytesIO(b"GET /a?b=1\n"), out)
        self.assertEqual(out.getvalue(), b"text/plain 5\nhello")

    def test_rejects_redirects_write_methods_privileged_ports_and_other_hosts(self):
        for request in [b"GET /redirect\n", b"GET /../x\n", b"GET /%2e%2e/x\n", b"POST /\n", b"GET //other/\n", b"GET http://other/\n", b"GET /\\other\n"]:
            with self.subTest(request=request), self.assertRaises(ValueError):
                preview.main("read", self.port, io.BytesIO(request), io.BytesIO())
        with self.assertRaises(ValueError):
            preview.main("probe", 22, io.BytesIO(), io.BytesIO())


if __name__ == "__main__":
    unittest.main()
