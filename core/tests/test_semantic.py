#!/usr/bin/env python3
"""Exercise the local semantic protocol using a deterministic fake Ollama server."""
import http.server
import json
import os
from pathlib import Path
import sqlite3
import subprocess
import tempfile
import threading
import unittest

JAR = Path(__file__).resolve().parents[2] / 'claude-memory/bin/memory.jar'

class Handler(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        data = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        text = data['input'].lower()
        if data['model'] == 'failing-model' and 'apa' in text:
            self.send_response(503)
            self.end_headers()
            return
        values = [1.0, 0.0] if 'pisic' in text or 'cat' in text else [0.0, 1.0]
        payload = json.dumps({'embeddings':[values]}).encode()
        self.send_response(200)
        self.send_header('Content-Length',str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)
    def log_message(self, *_):
        pass

class SemanticTest(unittest.TestCase):
    def test_batch_resume_search_and_stale(self):
        server=http.server.HTTPServer(('127.0.0.1',0),Handler)
        thread=threading.Thread(target=server.serve_forever,daemon=True)
        thread.start()
        try:
            with tempfile.TemporaryDirectory() as d:
                db=Path(d)/'memory.db'
                env=dict(os.environ,AIBRAIN_DB=str(db))
                def cmd(*args):
                    return subprocess.check_output(['java','-Daibrain.ollama.port='+str(server.server_port),'-jar',str(JAR),*args],env=env,text=True)
                cmd('stats')
                with sqlite3.connect(db) as c:
                    c.execute("insert into sessions(id,source,ended_at) values('s','codex','2026-01-01')")
                    c.execute("insert into segments(session_id,idx,topic,summary,start_seq) values('s',0,'Pisici','miau',0)")
                    c.execute("insert into segments(session_id,idx,topic,summary,start_seq) values('s',1,'Apa','râu',1)")
                failed = subprocess.run(['java','-Daibrain.ollama.port='+str(server.server_port),'-jar',str(JAR),'semantic-sync','failing-model'],env=env,text=True,capture_output=True)
                self.assertNotEqual(failed.returncode,0)
                self.assertIn('semantic sync incomplete',failed.stderr)
                with sqlite3.connect(db) as c:
                    self.assertEqual(c.execute("select count(*) from semantic_vectors where model='failing-model'").fetchone()[0],1)
                self.assertIn('semantic sync complete: 2 segments indexed',cmd('semantic-sync','test-model','1'))
                self.assertIn('semantic sync complete: 0 segments indexed',cmd('semantic-sync','test-model'))
                self.assertIn('0 segments indexed',cmd('semantic-index','test-model','1'))
                self.assertIn('Pisici',cmd('semantic-search','test-model','cat').splitlines()[0])
                with sqlite3.connect(db) as c:
                    c.execute("update segments set summary='changed' where idx=0")
                self.assertNotIn('Pisici',cmd('semantic-search','test-model','cat'))
                self.assertIn('1 segments indexed',cmd('semantic-index','test-model','1'))
                with sqlite3.connect(db) as c:
                    c.execute("insert into index_queue values('s',0,1,'now')")
                self.assertIn('No current semantic results',cmd('semantic-search','test-model','cat'))
                cmd('forget-session','s')
                with sqlite3.connect(db) as c:
                    self.assertEqual(c.execute('select count(*) from semantic_vectors').fetchone()[0],0)
        finally:
            server.shutdown(); server.server_close(); thread.join()

if __name__ == '__main__':
    unittest.main()
