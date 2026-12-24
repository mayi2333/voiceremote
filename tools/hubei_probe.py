# -*- coding: utf-8 -*-
"""专找湖北卫视 + 补常用 CCTV；成功后合并进 channels_local.txt"""
import re, urllib.request
from concurrent.futures import ThreadPoolExecutor
UA={'User-Agent':'Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36'}

SRC=[
 'https://cdn.jsdelivr.net/gh/iptv-org/iptv@master/streams/cn.m3u',
 'https://cdn.jsdelivr.net/gh/Kimentanm/aptv@master/m3u/iptv.m3u',
 'https://cdn.jsdelivr.net/gh/qwerttvv/Beijing-IPTV@master/IPTV-Unicom.m3u',
 'https://cdn.jsdelivr.net/gh/vbskycn/iptv@master/tv/iptv4.m3u',
 'https://cdn.jsdelivr.net/gh/hujingguang/ChinaIPTV@main/cnTV_AutoUpdate.m3u8',
 'https://cdn.jsdelivr.net/gh/ssili126/tv@main/itvlist.m3u',
]

def parse(txt):
    out,cur=[],None
    for ln in txt.splitlines():
        ln=ln.strip()
        if not ln: continue
        if ln.startswith('#EXTINF'):
            m=re.search(r',(.+)$',ln); cur=m.group(1).strip() if m else None; continue
        if ln.startswith('#'): continue
        if ln.startswith('http') and cur: out.append((cur,ln)); cur=None
    return out

def ok(u):
    try:
        with urllib.request.urlopen(urllib.request.Request(u,headers=UA),timeout=7) as r:
            b=r.read(2000)
            h=b[:600].lower()
            return r.status in (200,206) and (b'#extm3u' in h or b'#ext-x' in b[:1200].lower() or b[0:1]==b'\x47')
    except Exception:
        return False

hits={}
for s in SRC:
    try:
        with urllib.request.urlopen(urllib.request.Request(s,headers=UA),timeout=10) as r:
            items=parse(r.read().decode('utf-8','replace'))
    except Exception as e:
        print('[skip]',s[:46],repr(e)[:40],flush=True); continue
    for n,u in items:
        low=n.lower()
        if ('\u6e56\u5317' in n) or ('hubei' in low):
            hits.setdefault('\u6e56\u5317\u536b\u89c6',[]).append((n,u))
        m=re.match(r'(?i)^cctv-?(\d{1,2})',n.replace(' ',''))
        if m and int(m.group(1)) in (2,5,6,7,9,11,14,15,16,17):
            hits.setdefault('CCTV-%d'%int(m.group(1)),[]).append((n,u))
    print('[src] %-46s items=%d hits=%d'%(s[:46],len(items),sum(len(v) for v in hits.values())),flush=True)

print('--- candidates ---',flush=True)
for k,v in hits.items():
    print(k, len(v), flush=True)
    for n,u in v[:6]: print('    ',n[:30],'|',u[:88],flush=True)

good={}
for k,v in hits.items():
    for n,u in v:
        if ok(u):
            good[k]=u; print('[OK] %-8s %-28s %s'%(k,n[:28],u[:88]),flush=True); break

existing=[]
try:
    for ln in open('/data/channels_local.txt',encoding='utf-8'):
        ln=ln.strip()
        if ',' in ln and ln.split(',',1)[1].startswith('http'): existing.append(ln)
except FileNotFoundError: pass

have={ln.split(',',1)[0] for ln in existing}
for k,u in good.items():
    if k not in have: existing.append('%s,%s'%(k,u))

def rank(ln):
    n=ln.split(',',1)[0]
    m=re.match(r'CCTV-(\d+)$',n)
    if m: return (0,int(m.group(1)))
    return (1,0)

order=['CCTV-%d'%i for i in range(1,18)]
rest=[ln for ln in existing if not ln.split(',',1)[0].startswith('CCTV-')]
rest.sort(key=lambda x:x.split(',',1)[0])
ls=[ln for ln in existing if ln.split(',',1)[0].startswith('CCTV-')]
ls.sort(key=rank)
final=ls+rest
open('/data/channels_local.txt','w',encoding='utf-8').write('\n'.join(final)+'\n')
print('[write] total=%d'%len(final),flush=True)
print('hubei=', 'YES' if '\u6e56\u5317\u536b\u89c6' in have or '\u6e56\u5317\u536b\u89c6' in good else 'NO',flush=True)
print('DONE',flush=True)
