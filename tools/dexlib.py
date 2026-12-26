# -*- coding: utf-8 -*-
"""极简 dex 解析/补丁工具（只做本项目需要的两件事：读方法表、改 code_off / 覆盖 code_item）。"""
import struct


def uleb(data, off):
    r = 0
    s = 0
    while True:
        b = data[off]
        off += 1
        r |= (b & 0x7f) << s
        if not (b & 0x80):
            break
        s += 7
    return r, off


def uleb_len(v):
    n = 1
    while v >= 0x80:
        v >>= 7
        n += 1
    return n


def enc_uleb(v):
    out = bytearray()
    while True:
        b = v & 0x7f
        v >>= 7
        if v:
            out.append(b | 0x80)
        else:
            out.append(b)
            break
    return bytes(out)


class Dex:
    def __init__(self, data):
        self.d = data
        (self.string_ids_size, self.string_ids_off,
         self.type_ids_size, self.type_ids_off,
         self.proto_ids_size, self.proto_ids_off,
         self.field_ids_size, self.field_ids_off,
         self.method_ids_size, self.method_ids_off,
         self.class_defs_size, self.class_defs_off) = struct.unpack_from('<12I', data, 0x38)
        self._str = {}

    def string(self, idx):
        if idx in self._str:
            return self._str[idx]
        off = struct.unpack_from('<I', self.d, self.string_ids_off + idx * 4)[0]
        _, p = uleb(self.d, off)
        e = self.d.index(b'\0', p)
        s = self.d[p:e].decode('utf-8', 'replace')
        self._str[idx] = s
        return s

    def type(self, idx):
        return self.string(struct.unpack_from('<I', self.d, self.type_ids_off + idx * 4)[0])

    def proto(self, idx):
        shorty, ret, params_off = struct.unpack_from('<3I', self.d, self.proto_ids_off + idx * 12)
        params = []
        if params_off:
            n = struct.unpack_from('<I', self.d, params_off)[0]
            for i in range(n):
                params.append(self.type(struct.unpack_from('<H', self.d, params_off + 4 + i * 2)[0]))
        return self.type(ret), params

    def method(self, idx):
        cls, proto, name = struct.unpack_from('<HHI', self.d, self.method_ids_off + idx * 8)
        ret, params = self.proto(proto)
        return self.type(cls), self.string(name), ret, params

    def class_defs(self):
        for i in range(self.class_defs_size):
            off = self.class_defs_off + i * 32
            vals = struct.unpack_from('<8I', self.d, off)
            yield vals  # class_idx, access, super, ifaces, src, annot, class_data_off, static_vals

    def find_class(self, desc):
        for i in range(self.class_defs_size):
            off = self.class_defs_off + i * 32
            cidx = struct.unpack_from('<I', self.d, off)[0]
            if self.type(cidx) == desc:
                return i, struct.unpack_from('<8I', self.d, off)
        return None, None

    def class_data(self, off):
        """返回 (direct_methods, virtual_methods)；每项 = (method_idx, access, code_off, code_off_pos, code_off_len)"""
        d = self.d
        p = off
        sf, p = uleb(d, p)
        inf, p = uleb(d, p)
        dm, p = uleb(d, p)
        vm, p = uleb(d, p)
        for _ in range(sf + inf):
            _, p = uleb(d, p)
            _, p = uleb(d, p)
        out = []
        for count in (dm, vm):
            arr = []
            midx = 0
            for _ in range(count):
                diff, p = uleb(d, p)
                midx += diff
                acc, p = uleb(d, p)
                pos = p
                coff, p = uleb(d, p)
                arr.append((midx, acc, coff, pos, p - pos))
            out.append(arr)
        return out[0], out[1]

    def code_item(self, off):
        regs, ins, outs, tries, dbg, n = struct.unpack_from('<4H2I', self.d, off)
        return dict(off=off, regs=regs, ins=ins, outs=outs, tries=tries, dbg=dbg, n=n,
                    insns_off=off + 16)
