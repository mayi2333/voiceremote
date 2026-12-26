# -*- coding: utf-8 -*-
"""把触屏版 FongMi APK 改包名 + 替换补丁 dex，产出未签名 APK。

用法：
    python tools/repack_fongmi.py <src.apk> <patched_classes.dex> <out.apk>

要点：
  * 包名 com.fongmi.android.tv -> com.family.hometv.app 恰好等长（21 字符），
    直接做字节替换即可，字符串池里的偏移全都不变（UTF-8 / UTF-16LE 两种编码都换）。
  * 改过字符串的 dex 必须重算校验和：**先 sha1（bytes[32:]）写进 [12:32]，
    再 adler32（bytes[12:]）写进 [8:12]**，顺序反了 dexdump 会报 Bad checksum。
  * 只碰 classes*.dex / AndroidManifest.xml / resources.arsc / res/*，其余条目原样拷贝。
"""
import hashlib
import struct
import sys
import zipfile
import zlib

OLD = b'com.fongmi.android.tv'
NEW = b'com.family.hometv.app'
OLD16 = 'com.fongmi.android.tv'.encode('utf-16-le')
NEW16 = 'com.family.hometv.app'.encode('utf-16-le')
# dex 里的类描述符是斜杠形式：Lcom/fongmi/android/tv/ui/...; 也必须一起换，否则 Manifest 指向的类找不到
OLD_S = b'com/fongmi/android/tv'
NEW_S = b'com/family/hometv/app'

assert len(OLD) == len(NEW) and len(OLD16) == len(NEW16) and len(OLD_S) == len(NEW_S)


def fix_dex(b):
    """重算 dex 校验和：先 signature(sha1) 再 checksum(adler32)。"""
    b = bytearray(b)
    b[12:32] = hashlib.sha1(bytes(b[32:])).digest()
    struct.pack_into('<I', b, 8, zlib.adler32(bytes(b[12:])) & 0xFFFFFFFF)
    return bytes(b)


def rename(b):
    return b.replace(OLD, NEW).replace(OLD16, NEW16).replace(OLD_S, NEW_S)


def main():
    src, patched_dex, out = sys.argv[1], sys.argv[2], sys.argv[3]
    patched = open(patched_dex, 'rb').read()
    zin = zipfile.ZipFile(src)
    zout = zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED)
    n_dex = n_hit = 0
    for item in zin.infolist():
        data = zin.read(item.filename)
        if item.filename == 'classes.dex':
            data = patched
        name = item.filename
        touched = False
        if name.endswith('.dex'):
            if OLD in data or OLD16 in data or OLD_S in data:
                data = rename(data)
                touched = True
            data = fix_dex(data)
            n_dex += 1
        elif name == 'AndroidManifest.xml' or name == 'resources.arsc' or name.startswith('res/'):
            if OLD in data or OLD16 in data:
                data = rename(data)
                touched = True
                n_hit += 1
        zi = zipfile.ZipInfo(item.filename, date_time=item.date_time)
        zi.compress_type = item.compress_type
        zi.external_attr = item.external_attr
        zi.internal_attr = item.internal_attr
        zi.create_system = item.create_system
        zout.writestr(zi, data)
    zout.close()
    print('dex=%d renamed_res=%d out=%s' % (n_dex, n_hit, out))


if __name__ == '__main__':
    main()
