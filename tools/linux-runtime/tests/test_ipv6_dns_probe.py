import importlib.util
import pathlib
import socket
import struct
import threading
import unittest


path = pathlib.Path(__file__).resolve().parents[1] / "ipv6_dns_probe.py"
spec = importlib.util.spec_from_file_location("ipv6_dns_probe", path)
dns = importlib.util.module_from_spec(spec)
spec.loader.exec_module(dns)


def reply(txid, flags=0x8180, answers=1):
    record = b"\xc0\x0c" + struct.pack("!HHIH4s", 1, 1, 60, 4, b"\xc0\x00\x02\x01")
    return struct.pack("!6H", txid, flags, 1, answers, 0, 0) + dns.QUESTION + record


class Ipv6DnsProbeTest(unittest.TestCase):
    def test_requires_matching_complete_response(self):
        self.assertTrue(dns.verified_answer(reply(42), 42))
        for invalid in [reply(41), reply(42, 0x0100), reply(42, 0x8380), reply(42, 0x8183),
                        reply(42, answers=0), reply(42)[:-1], reply(42).replace(b"dl-cdn", b"otherx")]:
            with self.subTest(frame=invalid):
                self.assertFalse(dns.verified_answer(invalid, 42))

    def test_udp_exchange_uses_ipv6(self):
        with socket.socket(socket.AF_INET6, socket.SOCK_DGRAM) as server:
            server.bind(("::1", 0))
            server.settimeout(4)

            def respond():
                request, address = server.recvfrom(4096)
                txid, = struct.unpack_from("!H", request)
                server.sendto(reply(txid), address)

            worker = threading.Thread(target=respond, daemon=True)
            worker.start()
            try:
                dns.probe("::1", server.getsockname()[1])
            finally:
                worker.join(5)
            self.assertFalse(worker.is_alive())
