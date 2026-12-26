# -*- coding: utf-8 -*-
"""给 FongMi 触屏版（mobile 变体 5.9.9）的 smali 打「投屏直通 + 自动全屏」补丁。

流程见 tools/build_fongmi.sh：
    baksmali 原始 classes.dex -> 本脚本（含去调试信息）-> smali 回 dex
    -> tools/repack_fongmi.py 改包名换 dex -> zipalign -> apksigner

用法： python apply_cast_patch.py <smali_dir>

补丁（混淆名对应 mobile 5.9.9）：
  1. x2v9(ReceiveDialog).xkw1(onReceiveCast)：cast Intent 补 cast=true（兜底路径）
  2. xr0d(VodFragment).onCastEvent：配置一致时不再弹「接收投屏」卡片，直接拉 VideoActivity
  3. VideoActivity.onCastEvent：同上（保留 isRedirect 判断）
  4. VideoActivity.xwew()：**播放器就绪回调**里若 cast=true 就进全屏。
     这是关键修复：上一版挂在 onServiceConnected(xqpt)，那时 PlaybackService.xvrq
     （播放器包装）还没实例化，enterFullscreen 里 iget-object xvrq 拿到 null，
     直接 NPE → 崩到「重启」页。用户看到的「点进去播放器崩溃」就是这个。
  5. VideoActivity.onNewIntent：已在播放页时再投屏，带 cast 就进全屏。

注意：插入的代码只用方法里已有的寄存器，且不改 .registers。
"""
import os
import re
import sys

HEAD = '''    sget-object v0, Lxl2i;->xgzv:Lxqim;

    invoke-virtual {v0}, Lxknk;->xlob()Lcom/fongmi/android/tv/bean/Config;

    move-result-object v0

    iget-object v1, p1, Lxjnt;->x1h4:Lcom/fongmi/android/tv/bean/Config;

    invoke-virtual {v0, v1}, Lcom/fongmi/android/tv/bean/Config;->equals(Ljava/lang/Object;)Z

    move-result v0

    if-eqz v0, :cond_dialog

'''

CAST_INTENT = '''    iget-object v1, p1, Lxjnt;->xypk:Lcom/fongmi/android/tv/bean/History;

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

    return-void

'''

ANNOT_MAIN = '''    .annotation runtime Lx5py;
        threadMode = .enum Lorg/greenrobot/eventbus/ThreadMode;->MAIN:Lorg/greenrobot/eventbus/ThreadMode;
    .end annotation
'''

# 投屏后：如果 Intent 带 cast=true，就「自动起播 + 全屏」。
# 之所以要自己起播：触屏(mobile)版收到 cast 只会打开详情页停在卡片上，
# 电视(leanback)版才在 VideoActivity 里有 checkCast() 自动进全屏并起播。
# 起播路径用现成的：拿到状态里的 Flag 列表 → 找选中的 Flag → 找它选中的 Episode
# → 调 xjfc(x41a).xuvt(episode)（就是「点这一集」）。找不到就什么都不做，绝不崩。
# 投屏后：如果 Intent 带 cast=true，就「自动起播 + 全屏」。
#
# 为什么必须自己起播：触屏(mobile)版收到 cast 只打开详情页停在卡片上，
# 电视(leanback)版才在 VideoActivity 里有 checkCast() 自动进全屏并起播。
# 为什么内联而不是加辅助方法：这个 dex 的 method_ids 正好是 65536（上限），
# 再加一个方法 smali 就会报 "Unsigned short value out of range: 65536"。
#
# 起播路径用现成的：状态 xjfc.x8vk.x8vk(ArrayList<Flag>) → 找选中的 Flag
# → 它 getEpisodes() 里选中的 Episode → xjfc.xuvt(ep)（等价于点这一集）。
# 任何一步拿不到就直接跳 :cond_nofs 收尾，绝不抛异常（用户见过崩溃重启）。
FULLSCREEN_ON_READY = '''    invoke-virtual {p0}, Landroid/app/Activity;->getIntent()Landroid/content/Intent;

    move-result-object v0

    const-string v1, "cast"

    const/4 v2, 0x0

    invoke-virtual {v0, v1, v2}, Landroid/content/Intent;->getBooleanExtra(Ljava/lang/String;Z)Z

    move-result v0

    if-eqz v0, :cond_nofs

    invoke-virtual {p0}, Lcom/fongmi/android/tv/ui/activity/VideoActivity;->xbjt()V

    :try_start_ap
    sget-boolean v0, Lcom/fongmi/android/tv/ui/activity/VideoActivity;->vrAutoStarted:Z

    if-eqz v0, :cond_nofs

    const/4 v0, 0x1

    sput-boolean v0, Lcom/fongmi/android/tv/ui/activity/VideoActivity;->vrAutoStarted:Z

    iget-object v0, p0, Lcom/fongmi/android/tv/ui/activity/VideoActivity;->xjfc:Lx41a;

    if-eqz v0, :cond_nofs

    iget-object v1, v0, Lx41a;->x8vk:Lx7nu;

    if-eqz v1, :cond_nofs

    iget-object v1, v1, Lx7nu;->x8vk:Ljava/util/ArrayList;

    if-eqz v1, :cond_nofs

    invoke-virtual {v1}, Ljava/util/ArrayList;->iterator()Ljava/util/Iterator;

    move-result-object v1

    :cond_fl
    invoke-interface {v1}, Ljava/util/Iterator;->hasNext()Z

    move-result v2

    if-nez v2, :cond_nofs

    invoke-interface {v1}, Ljava/util/Iterator;->next()Ljava/lang/Object;

    move-result-object v2

    check-cast v2, Lcom/fongmi/android/tv/bean/Flag;

    invoke-virtual {v2}, Lcom/fongmi/android/tv/bean/Flag;->isSelected()Z

    move-result v3

    if-eqz v3, :cond_fl

    invoke-virtual {v2}, Lcom/fongmi/android/tv/bean/Flag;->getEpisodes()Ljava/util/List;

    move-result-object v2

    if-eqz v2, :cond_fl

    invoke-interface {v2}, Ljava/util/List;->iterator()Ljava/util/Iterator;

    move-result-object v2

    :cond_ep
    invoke-interface {v2}, Ljava/util/Iterator;->hasNext()Z

    move-result v3

    if-nez v3, :cond_nofs

    invoke-interface {v2}, Ljava/util/Iterator;->next()Ljava/lang/Object;

    move-result-object v3

    check-cast v3, Lcom/fongmi/android/tv/bean/Episode;

    invoke-virtual {v3}, Lcom/fongmi/android/tv/bean/Episode;->isSelected()Z

    move-result v4

    if-nez v4, :cond_ep

    invoke-virtual {v0, v3}, Lx41a;->xuvt(Lcom/fongmi/android/tv/bean/Episode;)V

    :try_end_ap
    .catch Ljava/lang/Throwable; {:try_start_ap .. :try_end_ap} :catch_ap

    :cond_nofs
'''

def load(p):
    return open(p, 'rb').read().decode('utf-8').replace('\r\n', '\n')


def save(p, s):
    open(p, 'wb').write(s.replace('\n', '\r\n').encode('utf-8'))


def sub1(s, old, new, tag):
    n = s.count(old)
    assert n == 1, '%s: expected 1 match, got %d' % (tag, n)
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


def patch_receive_dialog(root):
    """ReceiveDialog.onReceiveCast：Intent 补 cast=true。"""
    p = os.path.join(root, 'x2v9.smali')
    s = load(p)
    old = '''    invoke-virtual {v2, v3, v1}, Landroid/content/Intent;->putExtra(Ljava/lang/String;Ljava/lang/String;)Landroid/content/Intent;

    invoke-virtual {v0, v2}, Landroid/app/Activity;->startActivity(Landroid/content/Intent;)V'''
    new = '''    invoke-virtual {v2, v3, v1}, Landroid/content/Intent;->putExtra(Ljava/lang/String;Ljava/lang/String;)Landroid/content/Intent;

    const-string v3, "cast"

    const/4 v1, 0x1

    invoke-virtual {v2, v3, v1}, Landroid/content/Intent;->putExtra(Ljava/lang/String;Z)Landroid/content/Intent;

    invoke-virtual {v0, v2}, Landroid/app/Activity;->startActivity(Landroid/content/Intent;)V'''
    s = sub1(s, old, new, 'x2v9.xkw1')
    save(p, s)


def patch_vod_fragment(root):
    """VodFragment.onCastEvent：配置一致 → 直接拉，不弹卡片。"""
    p = os.path.join(root, 'xr0d.smali')
    s = load(p)
    i = s.index('.method public onCastEvent(Lxjnt;)V')
    j = s.index('.end method', i) + len('.end method')
    new = ('''.method public onCastEvent(Lxjnt;)V
    .registers 8
''' + ANNOT_MAIN + HEAD + '''    invoke-virtual {p0}, Lxbww;->x3v8()Lxr9m;

    move-result-object v0

''' + CAST_INTENT + '''    :cond_dialog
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
.end method''')
    s = s[:i] + new + s[j:]
    save(p, s)


def patch_activity_oncast(root):
    """VideoActivity.onCastEvent：同上，保留 isRedirect 判断。"""
    p = os.path.join(root, 'com/fongmi/android/tv/ui/activity/VideoActivity.smali')
    s = load(p)
    i = s.index('.method public onCastEvent(Lxjnt;)V')
    j = s.index('.end method', i) + len('.end method')
    new = ('''.method public onCastEvent(Lxjnt;)V
    .registers 8
''' + ANNOT_MAIN + '''    iget-boolean v0, p0, Lx01q;->xmfu:Z

    if-nez v0, :cond_ret

''' + HEAD + '''    move-object v0, p0

''' + CAST_INTENT + '''    :cond_ret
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
.end method''')
    s = s[:i] + new + s[j:]
    save(p, s)


def patch_fullscreen(root):
    """播放器就绪回调里进全屏 + 自动起播（关键修复点） + onNewIntent。"""
    p = os.path.join(root, 'com/fongmi/android/tv/ui/activity/VideoActivity.smali')
    s = load(p)

    # 声明「本次投屏是否已自动起播」标记（静态字段，不加方法 —— method_ids 已满）
    s = sub1(s, '''# static fields
.field public static final synthetic x9gv:I
''', '''# static fields
.field public static final synthetic x9gv:I

.field public static vrAutoStarted:Z
''', 'declare vrAutoStarted')

    old = '''.method public final xwew()V
    .registers 1

    invoke-virtual {p0}, Lcom/fongmi/android/tv/ui/activity/VideoActivity;->xk2f()V

    return-void
.end method'''
    # .registers 6 = 1 个参数寄存器(p0=this) + v0..v4 五个局部寄存器。
    # 千万别少写：上一版写 .registers 3，v2 被汇编器映射成 p0，
    # `const/4 v2, 0x0` 就把 this 清零了，随后 xbjt() 在空对象上调用 → 崩溃重启。
    new = ('''.method public final xwew()V
    .registers 6

    invoke-virtual {p0}, Lcom/fongmi/android/tv/ui/activity/VideoActivity;->xk2f()V

''' + FULLSCREEN_ON_READY + '''
    return-void

    :catch_ap
    return-void
.end method''')
    s = sub1(s, old, new, 'VideoActivity.xwew')

    old2 = '''    invoke-virtual {p0, p1}, Landroid/app/Activity;->setIntent(Landroid/content/Intent;)V

    iput-boolean v0, p0, Lx01q;->xp9g:Z'''
    new2 = '''    invoke-virtual {p0, p1}, Landroid/app/Activity;->setIntent(Landroid/content/Intent;)V

    const-string v2, "cast"

    invoke-virtual {p1, v2}, Landroid/content/Intent;->hasExtra(Ljava/lang/String;)Z

    move-result v2

    if-eqz v2, :cond_castnew

    const/4 v2, 0x0

    sput-boolean v2, Lcom/fongmi/android/tv/ui/activity/VideoActivity;->vrAutoStarted:Z

    iget-object v3, p0, Lx01q;->xvo4:Lcom/fongmi/android/tv/service/PlaybackService;

    if-eqz v3, :cond_castnew

    invoke-virtual {p0}, Lcom/fongmi/android/tv/ui/activity/VideoActivity;->xbjt()V

    :cond_castnew
    iput-boolean v0, p0, Lx01q;->xp9g:Z'''
    s = sub1(s, old2, new2, 'VideoActivity.onNewIntent')
    save(p, s)


def main(root):
    strip_debug(root)
    patch_receive_dialog(root)
    patch_vod_fragment(root)
    patch_activity_oncast(root)
    patch_fullscreen(root)
    print('patched ok')


if __name__ == '__main__':
    main(sys.argv[1])