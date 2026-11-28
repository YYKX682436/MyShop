#!/usr/bin/env python3
"""Loopback-only byte echo for the isolated debug file-input fixture. No business data is stored."""
import argparse
import hashlib
import json
from email.parser import BytesParser
from email.policy import default
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

parser = argparse.ArgumentParser()
parser.add_argument("--receipts", help="Optional JSONL metadata/hash evidence, never file contents")
options = parser.parse_args()


class Handler(BaseHTTPRequestHandler):
    def cors(self):
        self.send_header("Access-Control-Allow-Origin", "https://files.fixture.test")
        self.send_header("Access-Control-Allow-Private-Network", "true")
        self.send_header("Access-Control-Allow-Methods", "POST,OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Content-Type")
        self.send_header("Content-Type", "application/json")

    def do_OPTIONS(self):
        self.send_response(204)
        self.cors()
        self.end_headers()

    def do_POST(self):
        size = int(self.headers.get("Content-Length", "0"))
        if self.path != "/echo" or not 0 < size <= 32 * 1024 * 1024:
            self.send_error(400)
            return
        message = BytesParser(policy=default).parsebytes(
            ("Content-Type: " + self.headers["Content-Type"] + "\r\nMIME-Version: 1.0\r\n\r\n").encode()
            + self.rfile.read(size)
        )
        files = []
        for part in message.iter_parts():
            data = part.get_payload(decode=True)
            files.append({"name": part.get_filename(), "type": part.get_content_type(),
                          "size": len(data), "hash": hashlib.sha256(data).hexdigest()})
        receipt = json.dumps({"files": files}, ensure_ascii=False)
        if options.receipts:
            with open(options.receipts, "a", encoding="utf-8") as output:
                output.write(receipt + "\n")
        self.send_response(200)
        self.cors()
        self.end_headers()
        self.wfile.write(receipt.encode())


ThreadingHTTPServer(("127.0.0.1", 18726), Handler).serve_forever()
