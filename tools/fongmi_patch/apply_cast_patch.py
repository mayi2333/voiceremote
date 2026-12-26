# -*- coding: utf-8 -*-
"""给 FongMi 触屏版（mobile 变体）的 smali 打「投屏直通 + 自动全屏」补丁。

流程（见 tools/build_fongmi.sh）：
    baksmali 原始 classes.dex -> 去调试信息 -> 本脚本打补丁 -> smali 回 dex
    -> tools/repack_fongmi.py 改包名并替换 dex -> zipalign -> apksigner

用法： python apply_cast_patch.py <smali_dir>

补丁内容（对应手机版 FongMi 5.9.9 的混淆名）：
  1. x2v9(ReceiveDialog).xkw1(onReceiveCast)：创建 Intent 时多带 cast=true
  2. xr0d(VodFragment).onCastEvent：不再弹底部「接收投屏」卡片，直接 VideoActivity.cast
     （配置一致时直接拉；不一致仍走原来的弹窗逻辑兜底）
  3. VideoActivity.onCastEvent：同上（保留 isRedirect 判断）
  4. VideoActivity.xqpt(onServiceConnected)：Intent 带 cast=true 时直接 enterFullscreen()
  5. VideoActivity.onNewIntent：setIntent 后若带 cast 且服务已连，enterFullscreen()
"""
import os
import re
import sys

ANNOT = '''    .annotation runtime Lx5py;
        threadMode = .enum Lorg/greenrobot/eventbus/ThreadMode;->MAIN:Lorg/greenrobot/eventbus/ThreadMode;
    .end annotation
'''

DIRECT_BODY = '''    sget-object v0, Lxl2i;->xgzv:Lxqim;

    invoke-virtual {v0}, Lxknk;->xlob()Lcom/fongmi/android/tv/bean/Config;

    move-result-object v0

    iget-object v1, p1, Lxjnt;->x1h4:Lcom/fongmi/android/tv/bean/Config;

    invoke-virtual {v0, v1}, Lcom/fongmi/android/tv/bean/Config;->equals(Ljava/lang/Object;)Z

    move-result v0

    if-eqz v0, :cond_dialog

{ACT}

    move-result-object v0

    iget-object v1, p1, Lxjnt;->xypk:Lcom/fongmi/android/tv/bean/History;

    invoke-virtual {v1}, Lcom/fongmi/android/tv/bean/History;->copy()Lcom/fongmi/android/tv/bean/History;

    move-result-object v1

    invoke-virtual {v1}, Lcom/fongmi/android/tv/bean/History;->getVodPic()Ljava/lang/String;

    move-result-object v2

    invoke-static {v2}, Lx5xp;->xgzv(Ljava/lang/String;)Ljava/lang/String;

    move-result-object v2

    invoke-virtual {v1, v2}, Lcom/fongmi/android/tv/bean/History;->setVodPic(Ljava/lang/String;)V

    invoke-virtual {v1}, Lcom/fongmi/android/tv/bean/History;->getSiteKey()Ljava/lang/String;

    move-result-object v2

    invoke-virtual {v1}, Lcom/fongmi/android/tv/bean/History;->getVodId()Ljava/lang/String;

    move-result-object v3

    invoke-virtual {v1}, Lcom/fongmi/android/tv/bean/History;->getVodName()Ljava/lang/String;

    move-result-object v4

    invoke-virtual {v1}, Lcom/fongmi/android/tv/bean/History;->getVodPic()Ljava/lang/String;

    move-result-object v5

    invoke-static {v0, v2, v3, v4, v5}, Lcom/fongmi/android/tv/ui/activity/VideoActivity;->xe87(Landroid/app/Activity;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Landroid/content/Intent;

    move-result-object v2

    const-string v3, "history"

    invoke-virtual {v1}, Lcom/fongmi/android/tv/bean/History;->toString()Ljava/lang/String;

    move-result-object v1

    invoke-virtual {v2, v3, v1}, Landroid/content/Intent;->putExtra(Ljava/lang/String;Ljava/lang/String;)Landroid/content/Intent;

    const-string v3, "cast"

    const/4 v1, 0x1

    invoke-virtual {v2, v3, v1}, Landroid/content/Intent;->putExtra(Ljava/lang/String;Z)Landroid/content/Intent;

    invoke-virtual {v0, v2}, Landroid/app/Activity;->startActivity(Landroid/content/Intent;)V

'''


def load(p):
    return open(p, 'rb').read().decode('utf-8').replace('\r\n', '\n')


def save(p, s):
    open(p, 'wb').write(s.replace('\n', '\r\n').encode('utf-8'))


def sub1(s, old, new, tag):
    assert s.count(old) == 1, '%s: expected 1 match, got %d' % (tag, s.count(old))
    return s.replace(old, new)


def strip_debug(root):
    n = 0
    for dirpath, _, files in os.walk(root):
        for fn in files:
            if not fn.endswith('.smali'):
                continue
            p = os.path.join(dirpath, fn)
            s = open(p, 'rb').read().decode('utf-8')
            s2 = re.sub(r'(?m)^[ \t]*\.(line|local|end local|restart local|prologue|epilogue)\b.*\r?\n', '', s)
            if s2 != s:
                open(p, 'wb').write(s2.encode('utf-8'))
                n += 1
    print('stripped debug lines in %d smali files' % n)


def main(root):
    strip_debug(root)

    # 1) ReceiveDialog.onReceiveCast：Intent 多带 cast=true
    p = os.path.join(root, 'x2v9.smali')
    s = load(p)
    old = '''    invoke-virtual {v2, v3, v1}, Landroid/content/Intent;->putExtra(Ljava/lang/String;Ljava/lang/String;)Landroid/content/Intent;

    .line 69
    .line 70
    .line 71
    invoke-virtual {v0, v2}, Landroid/app/Activity;->startActivity(Landroid/content/Intent;)V'''
    # 去调试行后 .line 行已不存在，这里用不含 .line 的版本
    old = '''    invoke-virtual {v2, v3, v1}, Landroid/content/Intent;->putExtra(Ljava/lang/String;Ljava/lang/String;)Landroid/content/Intent;

    invoke-virtual {v0, v2}, Landroid/app/Activity;->startActivity(Landroid/content/Intent;)V'''
    new = '''    invoke-virtual {v2, v3, v1}, Landroid/content/Intent;->putExtra(Ljava/lang/String;Ljava/lang/String;)Landroid/content/Intent;

    const-string v3, "cast"

    const/4 v1, 0x1

    invoke-virtual {v2, v3, v1}, Landroid/content/Intent;->putExtra(Ljava/lang/String;Z)Landroid/content/Intent;

    invoke-virtual {v0, v2}, Landroid/app/Activity;->startActivity(Landroid/content/Intent;)V'''
    s = sub1(s, old, new, 'x2v9.xkw1')
    save(p, s)

    # 2) VodFragment.onCastEvent
    p = os.path.join(root, 'xr0d.smali')
    s = load(p)
    i = s.index('.method public onCastEvent(Lxjnt;)V')
    j = s.index('.end method', i) + len('.end method')
    new_method = '''.method public onCastEvent(Lxjnt;)V
    .registers 8
''' + ANNOT + '''
''' + DIRECT_BODY.replace('{ACT}', 'invoke-virtual {p0}, Lxbww;->x3v8()Lxr9m;') + '''    return-void

    :cond_dialog
    new-instance v0, Lx2v9;

    invoke-direct {v0}, Lx2v9;-><init>()V

    iput-object p1, v0, Lx2v9;->xafn:Lxjnt;

    invoke-virtual {p0}, Lxbww;->xvno()Lxhdt;

    move-result-object p1

    iget-object p1, p1, Lxhdt;->x8vk:Lxwxm;

    invoke-virtual {p1}, Lxwxm;->xeu2()Ljava/util/List;

    move-result-object p1

    invoke-interface {p1}, Ljava/util/List;->iterator()Ljava/util/Iterator;

    move-result-object p1

    :cond_15
    invoke-interface {p1}, Ljava/util/Iterator;->hasNext()Z

    move-result v1

    if-eqz v1, :cond_26

    invoke-interface {p1}, Ljava/util/Iterator;->next()Ljava/lang/Object;

    move-result-object v1

    check-cast v1, Lxbww;

    instance-of v1, v1, Lx2v9;

    if-eqz v1, :cond_15

    return-void

    :cond_26
    invoke-virtual {p0}, Lxbww;->xvno()Lxhdt;

    move-result-object p0

    const/4 p1, 0x0

    invoke-virtual {v0, p0, p1}, Lxecf;->xd1m(Lxhdt;Ljava/lang/String;)V

    return-void
.end method'''
    s = s[:i] + new_method + s[j:]
    save(p, s)

    # 3) VideoActivity.onCastEvent
    p = os.path.join(root, 'com/fongmi/android/tv/ui/activity/VideoActivity.smali')
    s = load(p)
    i = s.index('.method public onCastEvent(Lxjnt;)V')
    j = s.index('.end method', i) + len('.end method')
    new_method = '''.method public onCastEvent(Lxjnt;)V
    .registers 8
''' + ANNOT + '''
    iget-boolean v0, p0, Lx01q;->xmfu:Z

    if-nez v0, :cond_ret

''' + DIRECT_BODY.replace('{ACT}', 'move-object v0, p0').replace('''
    move-result-object v0
''', '\n', 1) + '''    :cond_ret
    return-void

    :cond_dialog
    new-instance v0, Lx2v9;

    invoke-direct {v0}, Lx2v9;-><init>()V

    iput-object p1, v0, Lx2v9;->xafn:Lxjnt;

    invoke-virtual {p0}, Lxr9m;->xus6()Lxhdt;

    move-result-object p1

    iget-object p1, p1, Lxhdt;->x8vk:Lxwxm;

    invoke-virtual {p1}, Lxwxm;->xeu2()Ljava/util/List;

    move-result-object p1

    invoke-interface {p1}, Ljava/util/List;->iterator()Ljava/util/Iterator;

    move-result-object p1

    :cond_19
    invoke-interface {p1}, Ljava/util/Iterator;->hasNext()Z

    move-result v1

    if-eqz v1, :cond_2a

    invoke-interface {p1}, Ljava/util/Iterator;->next()Ljava/lang/Object;

    move-result-object v1

    check-cast v1, Lxbww;

    instance-of v1, v1, Lx2v9;

    if-eqz v1, :cond_19

    return-void

    :cond_2a
    invoke-virtual {p0}, Lxr9m;->xus6()Lxhdt;

    move-result-object p0

    const/4 p1, 0x0

    invoke-virtual {v0, p0, p1}, Lxecf;->xd1m(Lxhdt;Ljava/lang/String;)V

    return-void
.end method'''
    s = s[:i] + new_method + s[j:]

    # 4) onServiceConnected(xqpt) 末尾：cast 直接全屏
    old4 = '''    :cond_29
    :goto_29
    invoke-virtual {p0}, Lcom/fongmi/android/tv/ui/activity/VideoActivity;->xefx()Z

    move-result v0

    if-eqz v0, :cond_38

    invoke-static {p0}, Lx3v8;->xly3(Landroid/content/Context;)Z

    move-result v0

    if-eqz v0, :cond_38

    invoke-virtual {p0}, Lcom/fongmi/android/tv/ui/activity/VideoActivity;->xbjt()V

    :cond_38
    return-void'''
    new4 = '''    :cond_29
    :goto_29
    invoke-virtual {p0}, Landroid/app/Activity;->getIntent()Landroid/content/Intent;

    move-result-object v0

    const-string v1, "cast"

    const/4 v2, 0x0

    invoke-virtual {v0, v1, v2}, Landroid/content/Intent;->getBooleanExtra(Ljava/lang/String;Z)Z

    move-result v0

    if-eqz v0, :cond_castfs

    invoke-virtual {p0}, Lcom/fongmi/android/tv/ui/activity/VideoActivity;->xbjt()V

    return-void

    :cond_castfs
    invoke-virtual {p0}, Lcom/fongmi/android/tv/ui/activity/VideoActivity;->xefx()Z

    move-result v0

    if-eqz v0, :cond_38

    invoke-static {p0}, Lx3v8;->xly3(Landroid/content/Context;)Z

    move-result v0

    if-eqz v0, :cond_38

    invoke-virtual {p0}, Lcom/fongmi/android/tv/ui/activity/VideoActivity;->xbjt()V

    :cond_38
    return-void'''
    s = sub1(s, old4, new4, 'VideoActivity.xqpt')

    # 5) onNewIntent：setIntent 后若带 cast 且服务已连接则全屏
    old5 = '''    invoke-virtual {p0, p1}, Landroid/app/Activity;->setIntent(Landroid/content/Intent;)V

    iput-boolean v0, p0, Lx01q;->xp9g:Z'''
    new5 = '''    invoke-virtual {p0, p1}, Landroid/app/Activity;->setIntent(Landroid/content/Intent;)V

    const-string v2, "cast"

    invoke-virtual {p1, v2}, Landroid/content/Intent;->hasExtra(Ljava/lang/String;)Z

    move-result v2

    if-eqz v2, :cond_castnew

    iget-object v3, p0, Lx01q;->xvo4:Lcom/fongmi/android/tv/service/PlaybackService;

    if-eqz v3, :cond_castnew

    invoke-virtual {p0}, Lcom/fongmi/android/tv/ui/activity/VideoActivity;->xbjt()V

    :cond_castnew
    iput-boolean v0, p0, Lx01q;->xp9g:Z'''
    s = sub1(s, old5, new5, 'VideoActivity.onNewIntent')
    save(p, s)
    print('patched ok')


if __name__ == '__main__':
    main(sys.argv[1])
