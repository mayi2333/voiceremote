import urllib.request, os
UA={'User-Agent':'Mozilla/5.0'}
base='https://raw.githubusercontent.com/FongMi/TV/fongmi/app/src/leanback/java/com/fongmi/android/tv/ui/activity/CastActivity.java'
for m in ('','https://ghproxy.net/'):
    try:
        with urllib.request.urlopen(urllib.request.Request(m+base,headers=UA),timeout=25) as r:
            t=r.read().decode('utf-8','replace')
        open('tools/fongmi/CastActivity.java','w',encoding='utf-8').write(t)
        print('ok size',len(t)); break
    except Exception as e:
        print('fail',repr(e)[:60])
