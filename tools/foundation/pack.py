"""Deterministic SLFP2 packer. No network or nonstandard libraries required."""
from pathlib import Path
import json,hashlib,struct,sys
root=Path(__file__).resolve().parent
assets=root.parents[1]/'app/src/main/assets/filmprofiles'
manifest=json.loads((assets/'manifest.json').read_text())
refs=json.loads((root/'reference.json').read_text())
calibration=json.loads((root/'calibration.json').read_text())
def sha(b): return hashlib.sha256(b).hexdigest()
def table(rows):
    n,m=len(rows),len(rows[0])
    assert n and m and all(len(r)==m for r in rows)
    return struct.pack('<II'+str(n*m)+'f',n,m,*(x for row in rows for x in row))
def encode(f):
    code=f['id']
    base=(assets/f['asset']).read_bytes()
    if sha(base)!=f['sha256']: raise ValueError(f'Stale v1 manifest for {code}')
    source=f['sourceFile']
    if not source.startswith('https://'):
        source=manifest['source']['repository']+'/blob/'+manifest['source']['revision']+'/'+source
    blocks={'META':code.encode(),'CORE':base}
    records=[]
    def record(tag,state,unit,conditions,url,digest):
        records.append('\t'.join([tag,state,unit,conditions,url,digest]))
    record('CORE','DERIVED','log10_H,D','SLFP1 H&D relative to 18% grey, auxiliary values are model inputs',source,f['sourceSha256'])
    for tag,q in calibration.get(code,{}).items():
        blocks[tag]=table(q['rows'])
        record(tag,q['state'],q['unit'],q['conditions'],q['url'],q['sha256'])
    if code in refs:
        ref=refs[code]
        def reference(tag,unit,conditions,rows):
            blocks[tag]=table(rows)
            record(tag,'MANUFACTURER',unit,conditions,ref['url']+'#page='+str(ref['page']),ref['sha256'])
        reference('HREF','EV,D_'+ref['channels'],ref['alignment']+' '+ref['protocol']+' '+ref['extraction'],ref['HREF'])
        if 'MTFR' in ref:
            reference('MTFR','cycles/mm,percent_'+ref['mtfChannels'],'reference only, '+ref['extraction'],ref['MTFR'])
        if code in ['velvia50','tmax100']:
            reference('RMS4','1000_sigma_D','48 um, D=1' if code=='velvia50' else '48 um, net D=1 D-76',[[9 if code=='velvia50' else 8]])
    blocks['PROV']='\n'.join(records).encode()
    body=b''.join(struct.pack('<4sI',tag.encode(),len(b))+b for tag,b in blocks.items())
    data=struct.pack('<4sIII',b'SLFP',2,len(blocks),len(body))+body
    return data+hashlib.sha256(data).digest(),list(blocks)
def write(path,data):
    if '--check' in sys.argv:
        if path.read_bytes()!=data: raise ValueError(f'Stale asset {path}')
    else: path.write_bytes(data)
if __name__=='__main__':
    dst=assets/'v2'
    dst.mkdir(exist_ok=True)
    index={}
    for f in manifest['files']:
        code=f['id']
        raw,tags=encode(f)
        write(dst/(code+'.slfp2'),raw)
        index[code]=dict(sha256=sha(raw),bytes=len(raw),blocks=tags)
    write(dst/'index.json',(json.dumps(index,indent=2)+'\n').encode())
    print(len(index),'profiles,',len(refs),'reference stocks')
