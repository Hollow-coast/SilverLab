"""Refresh compact, numerical calibration inputs from the local research archive."""
from pathlib import Path
import json,sys,hashlib
root=Path(__file__).resolve().parent
archive=root.parents[1]/'_devlog/science/v0.41'
inputs=archive/'inputs'
data={}
def put(key,tag,rows,state,unit,conditions,url,path):
    data.setdefault(key,{})[tag]=dict(rows=rows,state=state,unit=unit,conditions=conditions,
        url=url,sha256=hashlib.sha256(path.read_bytes()).hexdigest())
for f in json.loads((archive/'history/finalfit.json').read_text()):
    name=f['stock']
    put(name.lower(),'SCAN',[[round(x,6) for x in row] for row in f['matrix']],'DERIVED',
        'net_D_to_net_D','A7R IV D65 Rec2020 linear, 945 training patches, push 0',
        'https://github.com/arufahc/negicc/blob/81d8e02465928f7be44e2c4f4b72dfd3a2bd6312/profiles/'+name+'-A7R4-D65/bundle.json',inputs/'D65'/(name+'.json'))
hp=inputs/'grainifier/hp5-plus-ei1600-1pass.json'
bins=json.loads(hp.read_text())['per_bin'][:22]
put('hp5plus400','ACF1',[[v['d_mid'],v['sigma_grain_common'],v['autocorr_x'][1],v['autocorr_y'][1]] for v in bins],
    'MEASURED','D,sigma_D,rho_x,rho_y','EI1600 +2 35mm Coolscan V ED 4000 dpi single pass, Pontus Fyhr CC BY 4.0',
    'https://github.com/grainifier/grainifier/blob/671c52f5c674bd7bfe19473f1dfe1f1f37292e91/grainifier/profiles/'+hp.name,hp)
sys.path.insert(0,str(root.parent/'p2'))
from spectrum import spectrum,np
for f in ['250d','500t']:
    gray=inputs/'filmgrain'/(f+'.gray')
    frames=np.memmap(gray,dtype='<u2',mode='r',shape=(2,2304,4096))
    psd=[spectrum(a[128:-128,512:-512]) for a in frames]
    put('vision'+f,'NPSR',np.column_stack([np.arange(.06,.48,.04),*psd]).round(5).tolist(),
        'DERIVED','cycles/px,dB_fit,dB_check','16mm '+f+' scan proxy only, relative luma PSD, two adjacent frames',
        'https://freefilmgrain.org/grain/16mm-'+f+'/',gray)
# Parse literal numeric tables only. No external Python code is imported.
import ast
spectra=inputs/'spectra'
base='https://github.com/colour-science/colour/blob/v0.4.6/colour/'
def mapping(file,marker):
    text=(spectra/file).read_text().split(marker,1)[1]
    return ast.literal_eval('{'+text.split('{',1)[1].split('}',1)[0]+'}')
xyz=mapping('cmfs.py','"CIE 1931 2 Degree Standard Observer":')
light=mapping('sds.py','"D65":')
basis=ast.literal_eval((spectra/'mallett2019.py').read_text().split('np.array(',1)[1].split(')',1)[0].strip())
nm=list(range(380,781,5))
manifest=json.loads((root.parents[1]/'app/src/main/assets/filmprofiles/manifest.json').read_text())
for name in json.loads((root/'reference.json').read_text()):
    src=inputs/'fotufilm'/(name+'.json')
    meta=next(f for f in manifest['files'] if f['id']==name)
    if hashlib.sha256(src.read_bytes()).hexdigest()!=meta['sourceSha256']: raise ValueError(name)
    url=manifest['source']['repository']+'/blob/'+manifest['source']['revision']+'/'+meta['sourceFile']
    sp=json.loads(src.read_text())['spectral']
    def grid(tag,columns,units,notes,origin=url,file=src):
        rows=np.column_stack([nm,*columns]).tolist()
        put(name,tag,rows,'DERIVED','nm,'+units,notes,origin,file)
    grid('SENS',sp['layerSensitivity'],'relative_RGB','Fotufilm '+sp['kind']+' linear sensitivity')
    grid('BASI',np.array(basis).T,'reflectance_RGB','Mallett and Yuksel 2019 linear sRGB basis',base+'recovery/datasets/mallett2019.py',spectra/'mallett2019.py')
    grid('ILLU',[[light[n] for n in nm]],'relative_power','CIE D65',base+'colorimetry/datasets/illuminants/sds.py',spectra/'sds.py')
    if name not in ('hp5plus400','tmax100'):
        grid('DYES',sp['imageDyeDensity'],'D_CMY','Fotufilm '+sp['kind']+' incremental spectra, retain signed lobes')
        if 'minimumDensity' in sp:
            grid('BASE',[sp['minimumDensity']],'D','Minimum density with base')
        grid('CMFS',np.array([xyz[n] for n in nm]).T,'XYZ','CIE 1931 2 degree observer',base+'colorimetry/datasets/cmfs.py',spectra/'cmfs.py')
for stock,tag,file in [('portra400','E407','EnduraPremierPaperSpectra.swift'),
                       ('vision500t','P238','Vision2383PrintSpectra.swift')]:
    source=spectra/file
    curves=ast.literal_eval(source.read_text().split('static let layerSensitivity: [[Float]] = ',1)[1].split('\n    ]',1)[0]+'\n]')
    put(stock,tag,np.column_stack([nm,*curves]).tolist(),'DERIVED','nm,linear_CMY',
        'Fotufilm digitization '+file+'; modeled 3200 K enlarger',
        manifest['source']['repository']+'/blob/'+manifest['source']['revision']+'/Sources/FotufilmCore/'+file,source)
scan=data['portra400']['SCAN']
fit=json.loads((archive/'runs/print/fit.json').read_text())
put('portra400','PCAL',fit['matrix'],'DERIVED','linear_RGB_to_layers',
    'D65 IT8 945 training observations, neutral preserving, green fixed, ridge 5',
    scan['url'],inputs/'D65/Portra400.json')
(root/'calibration.json').write_text(json.dumps(data,indent=2)+'\n')
