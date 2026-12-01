#!/usr/bin/env python3
import hashlib
import http.server
import json
import os
from pathlib import Path
import sqlite3
import subprocess
import tempfile
import threading
import unittest

JAR=Path(__file__).resolve().parents[2]/'claude-memory/bin/memory.jar'
class Handler(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        data=json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        vector=[1.0,0.0] if 'graph' in data['input'].lower() else [0.0,1.0]
        payload=json.dumps({'embeddings':[vector]}).encode()
        self.send_response(200);self.send_header('Content-Length',str(len(payload)));self.end_headers();self.wfile.write(payload)
    def log_message(self,*args): pass
class ContextTest(unittest.TestCase):
    def test_scoped_bounded_fallback_and_stale_sources(self):
        server=http.server.HTTPServer(('127.0.0.1',0),Handler)
        thread=threading.Thread(target=server.serve_forever,daemon=True);thread.start()
        try:
            with tempfile.TemporaryDirectory() as d:
                db=Path(d)/'context.db'; env=dict(os.environ,AIBRAIN_DB=str(db))
                env.pop('AIBRAIN_EMBED_MODEL',None)
                def cmd(*a):return subprocess.check_output(['java','-Daibrain.ollama.port='+str(server.server_port),'-jar',str(JAR),*a],env=env,text=True)
                cmd('stats')
                with sqlite3.connect(db) as c:
                    c.execute("insert into sessions(id,source,project,ended_at,title) values('s','codex','-home-simboNotes','2026-01-01','Notebook')")
                    c.execute("insert into sessions(id,source,project,ended_at,title) values('other','codex','-home-other','2026-01-01','Other')")
                    c.execute("insert into messages(session_id,seq,role,text) values('s',0,'user','grafice decision')")
                    source_hash=hashlib.sha256(b'user\0grafice decision').hexdigest()
                    c.execute("insert into memories(kind,content,source_session,source_seq,source_hash,attribution,state,created_at) values('preference','graph layout','s',0,?,'user','active','2026-01-01')",(source_hash,))
                    c.execute("insert into segments(session_id,idx,topic,summary,start_seq) values('s',0,'Grafice','Graph design is chosen',0)")
                    c.execute("insert into messages(session_id,seq,role,text) values('other',0,'user','grafice private')")
                    c.execute("insert into segments(session_id,idx,topic,summary,start_seq) values('other',0,'Grafice','Graph other project',0)")
                    for sid,summary in [('s','Graph design is chosen'),('other','Graph other project')]:
                        h=hashlib.sha256(('Grafice\n'+summary).encode()).hexdigest()
                        c.execute("insert into semantic_vectors values(?,0,'bge-m3',?,'[1.0,0.0]')",(sid,h))
                raw=cmd('relevant-context','graph choice','--project','simboNotes','--max-chars','900')
                out=json.loads(raw);self.assertLessEqual(len(raw.rstrip('\n')),900)
                self.assertEqual('available',out['semantic']);self.assertTrue(out['results'])
                self.assertTrue(all(x['session_id']=='s' for x in out['results']))
                self.assertTrue(all('seq' in x for x in out['results']))
                self.assertTrue(any(x['kind']=='Memory' for x in out['results']))
                profile=json.loads(cmd('project-profile','simboNotes'))
                self.assertEqual('graph layout',profile['memories'][0]['text'])
                hook=subprocess.check_output(['java','-Daibrain.ollama.port='+str(server.server_port),'-jar',str(JAR),'hook'],env=env,input=json.dumps({'cwd':'/home/simboNotes'}),text=True)
                self.assertIn('graph layout',json.loads(hook)['hookSpecificOutput']['additionalContext'])
                with sqlite3.connect(db) as c:
                    c.execute("insert into sessions(id,source,project,ended_at,title) values('global','codex','-home-alex','2026-01-01','Global')")
                    c.execute("insert into segments(session_id,idx,topic,summary,start_seq) values('global',0,'simboNotes graph','Graph project decision',0)")
                    h=hashlib.sha256(b'simboNotes graph\nGraph project decision').hexdigest()
                    c.execute("insert into semantic_vectors values('global',0,'bge-m3',?,'[1.0,0.0]')",(h,))
                cross=json.loads(cmd('relevant-context','graph choice','--project','simboNotes'))
                self.assertTrue(any(x['session_id']=='global' for x in cross['results']))
                with sqlite3.connect(db) as c:c.execute("insert into index_queue values('s',0,1,'now')")
                stale=json.loads(cmd('relevant-context','graph','--project','simboNotes'))
                self.assertFalse(any(x['kind']=='Topic' and x['session_id']=='s' for x in stale['results']))
                lex=json.loads(cmd('context','grafice','--project','simboNotes','--lexical-only'))
                self.assertEqual('disabled',lex['semantic']);self.assertTrue(lex['results'])
                fallback=subprocess.check_output(['java','-Daibrain.ollama.port=1','-jar',str(JAR),'relevant-context','grafice','--project','simboNotes'],env=env,text=True)
                self.assertEqual('unavailable',json.loads(fallback)['semantic'])
                self.assertTrue(json.loads(fallback)['results'])
                self.assertIn('[0]',cmd('context','s','0'))
                self.assertEqual([],json.loads(cmd('relevant-context','unfindableterm','--project','simboNotes','--lexical-only'))['results'])
                with sqlite3.connect(db) as c:c.execute("update messages set text='different source' where session_id='s'")
                self.assertEqual([],json.loads(cmd('project-profile','simboNotes'))['memories'])
        finally:
            server.shutdown();server.server_close();thread.join()
if __name__=='__main__':unittest.main()
