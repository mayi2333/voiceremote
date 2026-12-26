# -*- coding: utf-8 -*-
"""静态审查打过补丁的方法（直接解析 smali 文本，不依赖字节码解码表）。

用法： python tools/audit_patch.py <smali_dir>

检查两类最容易出错的点：
  1. 寄存器越界：指令里出现的 vN / pN 超过了 .registers 声明的范围。
     （上一版 .registers 写小 1，v2 被汇编器映射成 p0，把 this 清零 → 崩到重启页。）
  2. 标签悬空：goto/if/.catch 指向的 :cond_xxx 在方法内不存在。
"""
import os
import re
import sys

# 我们改过的方法（类描述符, 方法名）
WATCH = (
    ('Lcom/family/hometv/app/ui/activity/VideoActivity;', 'xwew'),
    ('Lcom/family/hometv/app/ui/activity/VideoActivity;', 'onCastEvent'),
    ('Lcom/family/hometv/app/ui/activity/VideoActivity;', 'onNewIntent'),
    ('Lxr0d;', 'onCastEvent'),
    ('Lx2v9;', 'xkw1'),
)

# 只匹配「指令位置」的寄存器：排除 .registers/.param/.local 等伪指令行
INST = re.compile(r'^\s*(?:[\w/\-]+)\s*[({\s]')
REG = re.compile(r'\b([vp])(\d+)\b')
LABEL_DEF = re.compile(r'^\s*:([A-Za-z_]\w*)\s*$')
LABEL_REF = re.compile(r':([A-Za-z_]\w*)')
JMP_REF = re.compile(r'\b(goto(?:/16|/32)?|if-\w+|packed-switch|sparse-switch)\b[^\n]*?:([A-Za-z_]\w*)')
CATCH_REF = re.compile(r'\.catch[^\n]*?\{:([A-Za-z_]\w*)\s*\.\.\s*:([A-Za-z_]\w*)\}\s*:([A-Za-z_]\w*)')


def methods_in(path, want):
    s = open(path, 'rb').read().decode('utf-8', 'replace').replace('\r\n', '\n')
    out = []
    i = s.find('.method')
    while i >= 0:
        j = s.find('.end method', i)
        if j < 0:
            break
        head = s[i:s.find('\n', i)]
        if re.search(r'\b%s\(' % re.escape(want), head):
            out.append(s[i:j])
        i = s.find('.method', j)
    return out


def check_method(name, body):
    issues = []
    m = re.search(r'\.registers\s+(\d+)', body)
    if not m:
        return ['%s: no .registers line' % name]
    total = int(m.group(1))
    # 参数个数（含 this）：从方法签名数
    head = body[:body.find('\n')]
    params = head[head.find('(') + 1:head.rfind(')')]
    nparam = 0
    if 'static' not in head:
        nparam += 1  # this
    if params.strip():
        # 每个类型占 1 个（J/D 占 2）
        for t in re.findall(r'\[*(?:[ZBCSIJFD]|L[^;]+;)', params):
            nparam += 2 if t in ('J', 'D') else 1
    if total < nparam:
        issues.append('%s: .registers %d < params %d' % (name, total, nparam))

    # 标签定义/引用
    labels = set()
    for line in body.split('\n'):
        mm = LABEL_DEF.match(line)
        if mm:
            labels.add(mm.group(1))
    refs = set(c for line in body.split('\n')
               for c in JMP_REF.findall(line) and [x[1] for x in JMP_REF.findall(line)])
    for m2 in CATCH_REF.finditer(body):
        refs.add(m2.group(1)); refs.add(m2.group(2)); refs.add(m2.group(3))
    # switch 表里的目标
    for m3 in re.finditer(r':(array_\w+)', body):
        pass
    # switch 的目标形如 :pswitch_xx 出现在 packed-switch 之后，同样走 JMP_REF 捕获不到，
    # 这里把所有「以 : 开头且出现在 .packed-switch 段」的标签也当引用
    for blk in re.findall(r'\.packed-switch[\s\S]*?\.end packed-switch', body):
        refs |= set(LABEL_REF.findall(blk))
    for blk in re.findall(r'\.sparse-switch[\s\S]*?\.end sparse-switch', body):
        refs |= set(LABEL_REF.findall(blk))
    miss = {r for r in refs if r not in labels}
    if miss:
        issues.append('%s: dangling labels %s' % (name, sorted(miss)[:6]))

    # 寄存器编号范围
    bad = []
    for line in body.split('\n'):
        st = line.strip()
        if not st or st.startswith('.') or st.startswith('#'):
            continue
        if LABEL_DEF.match(line):
            continue
        # 去掉字符串字面量与类描述符，避免误判
        t = re.sub(r'"[^"]*"', '""', st)
        t = re.sub(r'\bL[^;]*;', '', t)
        for kind, num in REG.findall(t):
            n = int(num)
            if kind == 'v':
                if n >= total:
                    bad.append((st[:60], 'v%d >= %d' % (n, total)))
            else:  # pN：映射到 total - nparam + N
                lim = total - nparam
                if lim + n > total:
                    bad.append((st[:60], 'p%d out of %d regs' % (n, total)))
                if n >= nparam:
                    bad.append((st[:60], 'p%d beyond %d params' % (n, nparam)))
    if bad:
        issues.append('%s: register overflow %s' % (name, bad[:4]))
    return issues


def main(smali_dir):
    total_issues = 0
    for cls_desc, meth in WATCH:
        p = os.path.join(smali_dir, cls_desc[1:-1] + '.smali')
        if not os.path.isfile(p):
            print('!! smali missing', p)
            total_issues += 1
            continue
        bodies = methods_in(p, meth)
        if not bodies:
            print('!! method not found', cls_desc, meth)
            total_issues += 1
            continue
        for b in bodies:
            iss = check_method('%s.%s' % (cls_desc.split('/')[-1], meth), b)
            if iss:
                total_issues += len(iss)
                for x in iss:
                    print('!!', x)
            else:
                print('OK  %-40s %-12s' % (cls_desc, meth))
    print('\nissues:', total_issues)
    return 1 if total_issues else 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1]))