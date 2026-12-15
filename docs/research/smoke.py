"""Standalone CPU smoke. No connection to existing databases."""
import os, sys, tempfile, subprocess, secrets, socket, ctypes
from pathlib import Path
from time import perf_counter as clock
from statistics import mean
os.environ.update(OPENBLAS_NUM_THREADS="1", RAYON_NUM_THREADS="1", TOKENIZERS_PARALLELISM="false")
import numpy as np
import onnxruntime as ort
import psycopg, pgserver
from tokenizers import Tokenizer

def rss():
    mem = (ctypes.c_size_t * 12)()
    ctypes.windll.psapi.GetProcessMemoryInfo(ctypes.c_void_p(-1),
                                              ctypes.byref(mem), ctypes.sizeof(mem))
    return mem[2] / 2**20

data = Path(__file__).with_name("cases.txt").read_text(encoding="utf8").splitlines()
rows = [x.split("|") for x in data if x and not x.startswith("#")]
msgs = {}
for row in rows:
    if len(row)==6:
        i,c,t,a,p,s=row
        msgs[int(i)]=(int(c), int(t) if t else None, int(p or 0), a+": "+s)
# Preserve the original research split. Stage 2.5 check cases run in HybridEvaluationIT.
cases=[x for x in rows if len(x)==7 and x[0] in ("dev","test")]
assert len(cases)==25 and len(msgs)==31
base=rss()
model=Path(sys.argv[1])
tok=Tokenizer.from_file(str(model/"tokenizer.json"))
tok.enable_padding(pad_id=1,pad_token="<pad>")
tok.enable_truncation(max_length=128)
opt=ort.SessionOptions()
opt.intra_op_num_threads=2
opt.inter_op_num_threads=1
session=ort.InferenceSession(str(model/"model.onnx"),opt,providers=["CPUExecutionProvider"])

def encode(texts):
    tokens=tok.encode_batch(texts)
    ids=np.array([t.ids for t in tokens],dtype=np.int64)
    mask=np.array([t.attention_mask for t in tokens],dtype=np.int64)
    feed=dict(input_ids=ids, attention_mask=mask, token_type_ids=np.zeros_like(ids))
    h=session.run(None,{i.name:feed[i.name] for i in session.get_inputs()})[0]
    v=(h*mask[:,:,None]).sum(1)/mask.sum(1)[:,None]
    return (v/np.linalg.norm(v,axis=1,keepdims=True)).astype('float32').tolist()

def evaluate(db,context):
    docs=[]
    for i,(c,t,p,s) in msgs.items():
        if context and p:
            assert msgs[p][:2]==(c,t)
            s=msgs[p][-1]+"\n"+s
        docs.append("passage: "+s)
    db.execute("truncate d")
    for start in range(0,len(docs),8):
        batch=docs[start:start+8]
        ts=clock()
        vectors=encode(batch)
        print("batch",len(batch),round((clock()-ts)*1000,2),"ms")
        for i,(doc,v) in enumerate(zip(batch,vectors),start+1):
            db.execute("insert into d values(%s,%s,%s,to_tsvector('russian',%s),%s::vector)",
                       (i,*msgs[i][:2],doc[9:].lower(),str(v)))
    db.execute("analyze d")
    stats=[]
    for split,kind,c,t,q,g,e in cases:
        args=(int(c),int(t) if t else None)
        ts=clock()
        vec=str(encode(["query: "+q])[0])
        t1=clock()
        lex="""select id from d, plainto_tsquery('russian',%s) x
               where c=%s and t is not distinct from %s and f @@ x
               order by ts_rank_cd(f,x) desc,id desc limit 10"""
        sem="""select id from d where c=%s and t is not distinct from %s
               order by v <=> %s::vector,id desc limit 10"""
        a=[r[0] for r in db.execute(lex,(q.lower(),*args))]
        t2=clock()
        b=[r[0] for r in db.execute(sem,(*args,vec))]
        t3=clock()
        score={}
        for rank in [a,b]:
            for n,i in enumerate(rank,1):
                assert msgs[i][:2]==args
                score[i]=score.get(i,0)+1/(60+n)
        h=sorted(score,key=lambda i:(-score[i],-i))
        end=clock()
        if not stats and context:
            for sql,params in [(lex,(q.lower(),*args)),(sem,(*args,vec))]:
                print(*[r[0] for r in db.execute("explain (analyze, costs off) "+sql,params) if "Sort Key" not in r[0]])
        ranks=[r.index(int(g))+1 if int(g) in r else 0 for r in (a,b,h)]
        print(split,kind,q,g,ranks, [r[:1] for r in (a,b,h)])
        stats.append((split,int(g),ranks,[bool(r) for r in (a,b,h)],
                      [t1-ts,t2-t1,t3-t2,end-t3,end-t1]))
    for split in ['dev','test']:
        for k in range(3):
            pos=[r[k] for s,g,r,_,_ in stats if s==split and g]
            neg=[a[k] for s,g,_,a,_ in stats if s==split and not g]
            print(context,split,k,len(pos),pos.count(1),sum(0<x<=3 for x in pos),
                  round(mean(1/x if x else 0 for x in pos),3),sum(neg))
    print("mean ms",np.mean([x[-1] for x in stats],axis=0)*1000,"RSS delta",rss()-base)

binpath=Path(pgserver.__file__).parent/"pginstall"/"bin"
with tempfile.TemporaryDirectory() as tmp:
    pw=Path(tmp)/"pw"
    pw.write_text(secrets.token_hex(24))
    with socket.socket() as sock:
        sock.bind(("127.0.0.1",0))
        port=sock.getsockname()[1]
    pg=Path(tmp)/"data"
    subprocess.run([binpath/"initdb.exe","-D",pg,"-U","lab","-A","scram-sha-256",
                    "--pwfile="+str(pw),"-E","UTF8","--locale=C"],check=True)
    ctl=[binpath/"pg_ctl.exe","-D",pg,"-w"]
    subprocess.run(ctl+["-l",Path(tmp)/"log","-o",f"-p {port} -h 127.0.0.1","start"],check=True)
    try:
        with psycopg.connect(host="127.0.0.1",port=port,user="lab",password=pw.read_text(),
                             dbname="postgres",autocommit=True) as db:
            db.execute("create extension vector")
            db.execute("create temp table d(id int,c int,t int,f tsvector,v vector(384))")
            db.execute("create index on d(c,t)")
            db.execute("create index on d using gin(f)")
            # Deliberately hold inference until the mock update is committed.
            import threading, concurrent.futures
            ready, release = threading.Event(), threading.Event()
            def worker():
                ready.set()
                assert release.wait(5)
                return encode(["passage: тест"]*8)
            db.execute("create temp table inbox(id int)")
            with concurrent.futures.ThreadPoolExecutor(1) as pool:
                job=pool.submit(worker)
                assert ready.wait(2)
                db.execute("insert into inbox values(1)")
                assert not job.done()
                release.set()
                assert len(job.result())==8
            evaluate(db,False)
            evaluate(db,True)
    finally:
        subprocess.run(ctl+["stop","-m","fast"],check=True)
        assert subprocess.run(ctl+["status"]).returncode==3
