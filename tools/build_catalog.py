#!/usr/bin/env python3
"""Genera app/src/main/assets/catalog.json.gz a partir del snapshot del catálogo de OpenCode
(packages/core/src/models-dev/snapshot.txt). Uso: python3 tools/build_catalog.py <snapshot.txt>"""
import json, sys, gzip, collections

src = sys.argv[1]
d = json.load(open(src))
out = []
for pid, p in d.items():
    if pid == 'meta' or not isinstance(p, dict):
        continue
    models = []
    for mid, m in p.get('models', {}).items():
        if m.get('type', 'chat') != 'chat':
            continue
        if m.get('status') in ('deprecated',):
            continue
        if not m.get('capabilities', {}).get('tools', {}).get('supported'):
            continue
        apis = m.get('api') or {}
        rec = m.get('recommended_api')
        pick = None
        for key in ([rec] if rec else []) + ['chat-completions', 'messages', 'generate-content', 'responses']:
            a = apis.get(key)
            if not a or not a.get('base_url'):
                continue
            if key == 'responses':
                key = 'chat-completions'  # OpenAI sirve /chat/completions en la misma base
            proto = {'chat-completions': 'c', 'messages': 'a', 'generate-content': 'g'}.get(key)
            if proto:
                pick = (proto, a['base_url'])
                break
        if not pick:
            continue
        cost = (m.get('cost') or {}).get('text', {})
        free = (cost.get('input', {}).get('price', 1) == 0 and cost.get('output', {}).get('price', 1) == 0)
        lim = m.get('limit') or {}
        models.append({'id': m['id'], 'n': m.get('name', m['id']), 'p': pick[0], 'u': pick[1],
                       'c': int(lim.get('context') or 0), 'o': int(lim.get('output') or 0),
                       'f': 1 if free else 0, 'v': 1 if any(str(x).startswith('image') for x in (m.get('modalities') or {}).get('input', [])) else 0, 'r': 1 if m.get('capabilities', {}).get('reasoning', {}).get('supported') else 0})
    if not models:
        continue
    models.sort(key=lambda x: x['n'].lower())
    out.append({'id': p['id'], 'name': p['name'], 'env': p.get('env', []), 'doc': p.get('doc', ''), 'models': models})
out.sort(key=lambda x: x['name'].lower())
raw = json.dumps({'v': 1, 'providers': out}, separators=(',', ':'), ensure_ascii=False).encode()
with gzip.GzipFile('app/src/main/assets/catalog.json.gz', 'wb', mtime=0) as f:
    f.write(raw)
n = sum(len(p['models']) for p in out)
print(len(out), 'proveedores', n, 'modelos', len(raw)//1024, 'KB json')
