"""Record or verify the local research archive, including inputs and run artifacts."""
from pathlib import Path
import hashlib, json, sys
root=Path(__file__).resolve().parent
repo=root.parents[1]
a=repo/'_devlog/science/v0.41'
urls=dict(line.split('\t') for line in (a/'downloads.tsv').read_text().splitlines())
for line in (root/'sources.tsv').read_text().splitlines():
    stock,url=line.split()
    urls['datasheets/'+stock+'.pdf']=url
urls['datasheets/portra160.pdf']='https://www.kodakprofessional.com/sites/default/files/2025-07/e4051.pdf'
urls['articles/Beyer_HP5_Xtol.pdf']='https://www.fotografie-in-schwarz-weiss.de/images/stories/fotografie/filme-eintesten/HP5-Test/HP5-PLUS-Test-3.pdf'
manifest=json.loads((repo/'app/src/main/assets/filmprofiles/manifest.json').read_text())
src=manifest['source']
fot=src['repository']+'/blob/'+src['revision']+'/'
for f in manifest['files']:
    if f['sourceFile'].startswith('https:'): continue
    path='inputs/fotufilm/'+f['id']+'.json'
    if hashlib.sha256((a/path).read_bytes()).hexdigest()!=f['sourceSha256']: raise ValueError(path)
    urls[path]=fot+f['sourceFile']
def origin(path,p):
    if path in urls: return urls[path]
    group=p.parent.name
    if group in ['D65','TriLED']:
        return 'https://github.com/arufahc/negicc/blob/81d8e02465928f7be44e2c4f4b72dfd3a2bd6312/profiles/'+p.stem+'-A7R4-'+group+'/bundle.json'
    if group=='filmgrain':
        if p.suffix=='.gray': return 'FFmpeg gray16le frames 0,1 from inputs/filmgrain/'+p.stem+'.mov'
        return 'first 16 MiB https://freefilmgrain.org/dl/4k/freefilmgrain-16mm-'+p.stem+'-4k.mov'
    if group=='fotufilm': return fot+p.name
    if group=='grainifier':
        if p.name=='zen.json': return 'https://zenodo.org/records/22170495'
        return 'https://github.com/grainifier/grainifier/tree/671c52f5c674bd7bfe19473f1dfe1f1f37292e91'
    if group=='raw': return 'https://raw.pixls.us/ #4128 CC0'
    if path.startswith('history/'): return 'local prior experiments and chart crops (P2 / preparatory)'
    if path.startswith('runs/'): return 'local Android validation (see JOURNAL.md)'
    if path.startswith(('articles/','datasheets/','inputs/')): raise ValueError('Missing provenance '+path)
    return 'local archive metadata'
index=a/'INDEX.tsv'
rows=['path\tbytes\tsha256\tsource_or_method']
for p in sorted(a.rglob('*')):
    if not p.is_file() or p==index or p.name=='.DS_Store': continue
    path=p.relative_to(a).as_posix()
    rows.append('\t'.join([path,str(p.stat().st_size),hashlib.sha256(p.read_bytes()).hexdigest(),origin(path,p)]))
data='\n'.join(rows)+'\n'
if '--record' in sys.argv: index.write_text(data)
elif index.read_text()!=data: raise SystemExit('Archive changed. Check inputs and journal before --record.')
print(len(rows)-1,'files',hashlib.sha256(data.encode()).hexdigest())
