#!/usr/bin/env python3
"""Compare the actual native transform with frozen RGB goldens; no device claims."""
import argparse
import ctypes as c
import hashlib
import json
from pathlib import Path
from PIL import Image

p=argparse.ArgumentParser(description=__doc__)
p.add_argument('--library',type=Path,required=True)
p.add_argument('--reference',type=Path,required=True)
p.add_argument('--fixtures',type=Path,required=True)
p.add_argument('--output',type=Path,required=True)
p.add_argument('--mode',type=int,choices=range(6),default=0)
a=p.parse_args()
if a.output.exists():raise ValueError('Use a new evidence output')
lib=c.CDLL(str(a.library.resolve()))
lib.large_transform_rgba.argtypes=[c.c_void_p,c.c_int,c.c_int,c.c_int,c.c_int,c.c_void_p,c.c_int,c.c_void_p,c.c_int,c.POINTER(c.c_int),c.POINTER(c.c_int)]
lib.large_transform_rgba.restype=c.c_void_p
lib.large_free.argtypes=[c.c_void_p]
lib.large_error.restype=c.c_char_p
lib.large_last_timings.argtypes=[c.POINTER(c.c_double)]
lib.large_configure.argtypes=[c.c_int]
assert lib.large_configure(a.mode)==0
manifest=json.loads((a.reference/'manifest.json').read_text())
dst=(a.reference/manifest['srgb_profile']).read_bytes()
rows=[]
for row in manifest['items']:
 with Image.open(a.fixtures/row['file']) as im:
  rgba=im.convert('RGBA').tobytes();width,height=im.size
 src=(a.reference/row['source_icc_file']).read_bytes() if row['source_icc_file'] else None
 w,h=c.c_int(),c.c_int()
 ptr=lib.large_transform_rgba(rgba,width,height,width*4,row['orientation'],src,len(src or b''),dst,len(dst),c.byref(w),c.byref(h))
 if not ptr:raise RuntimeError(lib.large_error().decode())
 try:data=c.string_at(ptr,w.value*h.value*3)
 finally:lib.large_free(ptr)
 actual_sha=hashlib.sha256(data).hexdigest()
 same=actual_sha==row['large_input_sha256'] and [w.value,h.value]==[row['large_width'],row['large_height']]
 timings=(c.c_double*7)();lib.large_last_timings(timings)
 rows.append(dict(id=row['id'],width=w.value,height=h.value,sha256=actual_sha,identical=same,phase_ms=list(timings)))
 if not same:print(json.dumps(rows[-1]))
out=dict(scope='macOS host native transform parity, not Android evidence',mode=a.mode,measurements=len(rows),identical=sum(r['identical'] for r in rows),rows=rows)
a.output.write_text(json.dumps(out,indent=2)+'\n')
print(json.dumps({k:v for k,v in out.items() if k!='rows'}))
if not all(r['identical'] for r in rows):raise SystemExit(1)
