"""Read-only verification of the included local run. Run from any working directory."""
import json, hashlib, re, urllib.request, urllib.parse
from pathlib import Path
from xml.etree import ElementTree
BASE = Path(__file__).resolve().parent
SAMPLE = 1798342647878
VIDEO = BASE/"data"/str(SAMPLE)
URL = "http://127.0.0.1:5173"
goal = "理解视频核心内容，提炼关键结论，并给出带时间戳的证据和可执行建议"
opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

def get(path,**params):
    with opener.open(URL + path + "?" + urllib.parse.urlencode(params),timeout=10) as r:
        return json.load(r)

def sha(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()

def check():
    assert get("/health")["edition"]=="DOVideo-Local"
    assert sha(VIDEO/"video.webm")==sha(BASE.parent/"client/public/tree-lesson.webm")
    context=json.loads((VIDEO/"context.json").read_text(encoding="utf-8"))
    frames=context["segments"]
    times=[x["startMs"]//1000 for x in frames]
    assert times==[0,12,24,36,48]
    info=dict(id=SAMPLE,goal=goal,mode="GENERAL")
    report=get("/analysis/analysis-status",**info)
    assert report["state"]=="COMPLETED"
    output=report["result"]
    assert [int(t)*60+int(u) for t,u in re.findall(r'\[(\d+):(\d+)\]',output)]==times
    for f in frames:
        assert f["ocrTexts"][0] in output
        assert (BASE/f["evidenceFrames"][0]).is_file()
    assert all(t in output.split("## 视频证据")[0] for t in ("根→左→右","左→根→右","左→右→根"))
    hits=get("/analysis/evidence-search",id=SAMPLE,query="中序")
    assert [h["startMs"] for h in hits]==[24000]
    req=urllib.request.Request(URL+f"/clip/{SAMPLE}",headers={"Range":"bytes=0-1023"})
    with opener.open(req,timeout=10) as r:
        assert r.status==206 and r.read()==(VIDEO/"video.webm").read_bytes()[:1024]
    suites=[ElementTree.parse(f).getroot() for f in (BASE.parent/"server/target/surefire-reports").glob("TEST-*.xml")]
    result={attr:sum(int(s.attrib[attr]) for s in suites) for attr in ("tests","failures","errors","skipped")}
    assert result['tests']>=644 and not result['errors'] and not result['failures']
    print(json.dumps(dict(sample_hash=sha(VIDEO/"video.webm"),seconds=times,match_ms=hits[0]["startMs"],
        byte_range=206,upstream_java=result),indent=2))

if __name__=="__main__":
    if not __debug__: raise RuntimeError("Run without -O")
    check()

