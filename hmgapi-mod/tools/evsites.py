#!/usr/bin/env python3
"""The energy model's sites in a build of libautoreceiver_infobank.so, for mkrecipe.py.

usage: evsites.py --us <stock lib 48ee793a> --ceev <stock lib dbfe7bd2> <stock lib>

Prints the mkrecipe.py options for that build (--sites ISVALID,DEFAULT,REPORT --queue
QUEUEOUTGOING) after checking each site against both builds the fixed recipes were first
made for: SensorType_IsValid, SensorSource::handleSensorRequest and ::reportDiagnosticsData
with the same code (instructions and registers the same, branch and call targets reaching
the same symbol, imports by name through the PLT, literal-pool offsets aside), each site at
the same place in its function with the stock bytes mkrecipe.py expects; and
ProtocolEndpointBase::queueOutgoing (not exported) as the function Controller::
sendPingRequest calls at the same place, with the same code. Prints offsets only, never
bytes of a library. Needs pyelftools and capstone.
"""
import argparse, hashlib, re, site, struct, sys
sys.path.append(site.getusersitepackages())   # with python3 -I: a pip --user capstone, last on the path
from capstone import Cs, CS_ARCH_ARM, CS_MODE_THUMB, CS_GRP_JUMP, CS_GRP_CALL
from capstone.arm import ARM_OP_IMM
from elftools.elf.elffile import ELFFile
from io import BytesIO

md = Cs(CS_ARCH_ARM, CS_MODE_THUMB); md.detail = True

class Lib:
    def __init__(self, path):
        self.b = open(path, 'rb').read()
        self.md5 = hashlib.md5(self.b).hexdigest()
        e = ELFFile(BytesIO(self.b))
        self.byname, self.byaddr = {}, {}
        for s in e.get_section_by_name('.dynsym').iter_symbols():
            if s['st_value'] and s['st_info']['type'] == 'STT_FUNC':
                a = s['st_value'] & ~1
                self.byname[s.name] = (a, s['st_size'])
                self.byaddr.setdefault(a, []).append(s.name)
        self.text_end = max(seg['p_vaddr'] + seg['p_filesz'] for seg in e.iter_segments()
                            if seg['p_type'] == 'PT_LOAD' and seg['p_flags'] & 1)
        # PLT stubs (ARM: add ip,pc,#a; add ip,ip,#b; ldr pc,[ip,#c]!) as their import's name
        got = {}
        for sec in e.iter_sections():
            if sec.name == '.rel.plt':
                symtab = e.get_section(sec['sh_link'])
                for r in sec.iter_relocations():
                    got[r['r_offset']] = symtab.get_symbol(r['r_info_sym']).name
        plt = e.get_section_by_name('.plt')
        for a in range(plt['sh_addr'] + 0x14, plt['sh_addr'] + plt['sh_size'], 12):
            w = struct.unpack_from('<3I', self.b, a)
            assert [x & 0x0ffff000 for x in w] == [0x028fc000, 0x028cc000, 0x05bcf000], 'PLT entry %#x' % a
            rot = lambda x: ((x & 0xff) >> (2 * ((x >> 8) & 15))) | ((x & 0xff) << (32 - 2 * ((x >> 8) & 15))) & 0xffffffff
            slot = (a + 8 + rot(w[0]) + rot(w[1]) + (w[2] & 0xfff)) & 0xffffffff
            self.byaddr.setdefault(a, []).append('plt:' + got[slot])
        loads = [(seg['p_offset'], seg['p_vaddr']) for seg in e.iter_segments() if seg['p_type'] == 'PT_LOAD']
        assert loads[0] == (0, 0), 'first PT_LOAD not at offset 0: file offsets would not be addresses'

    def fn(self, name):
        return self.byname[name]

    def norm(self, start, size, internal=None):
        """instructions up to the literal pool, branch targets as symbols or offsets inside
        [internal) (default: this window), pc-relative loads without their offsets"""
        lo, hi = internal or (start, start + size)
        out, pool = [], start + size
        for i in md.disasm(self.b[start:start + size], start):
            if i.address >= pool:
                break
            m, ops = i.mnemonic, i.op_str
            if (i.group(CS_GRP_JUMP) or i.group(CS_GRP_CALL)) and i.operands and i.operands[-1].type == ARM_OP_IMM:
                t = i.operands[-1].imm
                if lo <= t < hi:
                    rep = '+%#x' % (t - lo)
                elif t in self.byaddr:
                    rep = sorted(self.byaddr[t])[0]
                else:
                    rep = 'local'
                ops = re.sub(r'#0x[0-9a-f]+$', rep, ops)
            elif m.startswith('ldr') and '[pc' in ops:
                t = ((i.address + 4) & ~3) + i.operands[1].mem.disp
                if start < t < pool:
                    pool = t
                ops = re.sub(r'#0x[0-9a-f]+\]', 'LIT]', ops)
            elif m == 'adr':
                ops = re.sub(r'#0x[0-9a-f]+', 'LIT', ops)
            out.append((i.address - start, m + ' ' + ops))
        return out, pool - start

    def calls(self, start, size):
        """(offset in window, target) of every bl/blx in the window's code"""
        out = []
        code, pool = self.norm(start, size)
        for i in md.disasm(self.b[start:start + pool], start):
            if i.mnemonic in ('bl', 'blx') and i.operands[-1].type == ARM_OP_IMM:
                out.append((i.address - start, i.operands[-1].imm))
        return out


def same(ref, ra, new, na, size, what, internal_ref=None, internal_new=None):
    A = ref.norm(ra, size, internal_ref); B = new.norm(na, size, internal_new)
    if A != B:
        for x, y in zip(A[0], B[0]):
            if x != y:
                print('   ref %#x %s | new %#x %s' % (ra + x[0], x[1], na + y[0], y[1]), file=sys.stderr)
        sys.exit('%s: the code differs from the reference build (%#x vs %#x)' % (what, ra, na))
    print('ok  %-34s same code as the reference (%d instructions)' % (what, len(A[0])), file=sys.stderr)



def same(ref, ra, new, na, size, what):
    if ref.norm(ra, size) != new.norm(na, size):
        sys.exit('%s: the code differs from the %s build (%#x vs %#x)' % (what, ref.md5[:8], ra, na))


VALID = '_Z18SensorType_IsValidi'
REQ = '_ZN12SensorSource19handleSensorRequestERK13SensorRequest'
DIAG = '_ZN12SensorSource21reportDiagnosticsDataEPhj'
PING = '_ZN10Controller15sendPingRequestExb'
# the sites in the two builds the fixed recipes were first made for (mkrecipe.py)
KNOWN = {'48ee793af8b86052503b8c952b034731': (0x144ec2, 0xbb29e, 0xbb638, 0xb1972),
         'dbfe7bd2e36152a50f97fed612cf6326': (0x144e82, 0xb14e6, 0xb18ac, 0xaf50a)}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--us', required=True)
    ap.add_argument('--ceev', required=True)
    ap.add_argument('lib')
    a = ap.parse_args()
    new = Lib(a.lib)
    found = set()
    for ref in (Lib(a.us), Lib(a.ceev)):
        sites = KNOWN[ref.md5]
        fns = [ref.fn(n) for n in (VALID, REQ, DIAG, PING)]
        nfns = [new.fn(n) for n in (VALID, REQ, DIAG, PING)]
        for n, (ra, rz), (na, nz) in zip((VALID, REQ, DIAG, PING), fns, nfns):
            assert rz == nz, n + ': size'
            same(ref, ra, new, na, rz, n)
        rc, nc = ref.calls(*fns[3]), new.calls(*nfns[3])
        assert [o for o, t in rc] == [o for o, t in nc], PING + ': calls'
        k = [t for o, t in rc].index(sites[3])
        queue = nc[k][1]
        same(ref, sites[3], new, queue, 26, 'ProtocolEndpointBase::queueOutgoing')
        got = tuple(nfns[i][0] + (sites[i] - fns[i][0]) for i in range(3)) + (queue,)
        for off, stock in zip(got, ('1428', '6ff00807', '2de9f041')):
            assert new.b[off:off + len(stock) // 2] == bytes.fromhex(stock), 'stock bytes at %#x' % off
        found.add(got)
    assert len(found) == 1, 'the two reference builds point at different sites'
    s = found.pop()
    print('--sites %#x,%#x,%#x --queue %#x' % s)


if __name__ == '__main__':
    main()
